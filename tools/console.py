#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
小剧场 · 片单控制台（手机 / PC 浏览器都能用）

一个不依赖 Web 框架的小服务：浏览 NAS 上的 SMB 目录、统计集数、下载文件、
可视化编排 tv.json（分区 / 必看 / 自动轮换 / 时段 / PIN），一键写回 NAS，写前自动备份。

    python tools/console.py                  # 只在本机开: http://127.0.0.1:8765/?k=访问码
    python tools/console.py --lan            # 同一 WiFi 下手机也能开
    python tools/console.py --lan --port 9000
    python tools/console.py --token mycode --no-browser

依赖：python -m pip install pysmb
配置：默认读仓库根的 nas.local.json（不进 Git），也可用 --config 或环境变量 KIDTV_CONFIG 指定。
安全：默认只监听 127.0.0.1；--lan 会监听 0.0.0.0，所有 API 都必须带访问码（.console_token）。
      访问码首次运行自动生成并记在 .console_token，手机可存书签长期用。
"""
from __future__ import annotations

import argparse
import collections
import datetime
import hashlib
import io
import json
import mimetypes
import os
import pathlib
import re
import secrets
import socket
import sys
import threading
import time
import traceback
import urllib.parse
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

try:
    from smb.SMBConnection import SMBConnection
except ImportError:
    print("缺少依赖，请先执行：python -m pip install pysmb")
    sys.exit(1)

try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass

# 源码运行：资源和数据都在仓库；PyInstaller 打包后：资源在临时解包目录，
# 配置和访问码必须放在 exe 同目录，否则每次启动都会丢。
FROZEN = bool(getattr(sys, "frozen", False))
BUNDLE = pathlib.Path(getattr(sys, "_MEIPASS", "")) if FROZEN else pathlib.Path(__file__).resolve().parent.parent
DATA_DIR = pathlib.Path(sys.executable).resolve().parent if FROZEN else BUNDLE
TOOLS = BUNDLE / "tools"
STATIC = TOOLS / "static"
if str(pathlib.Path(__file__).resolve().parent) not in sys.path:
    sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import cover_gen  # noqa: E402
EXAMPLE_FILE = BUNDLE / "nas.example.json"
TEMPLATE_FILE = pathlib.Path(os.environ.get("KIDTV_TEMPLATE") or (BUNDLE / "examples" / "tv.json"))


def _default_config() -> pathlib.Path:
    """打包 exe 放在 dist/ 时，自动继承项目根已有的 nas.local.json。"""
    if os.environ.get("KIDTV_CONFIG"):
        return pathlib.Path(os.environ["KIDTV_CONFIG"])
    mine = DATA_DIR / "nas.local.json"
    if mine.exists() or not FROZEN:
        return mine
    parent = DATA_DIR.parent / "nas.local.json"
    return parent if parent.exists() else mine


CONFIG_FILE = _default_config()
LOCAL_TV_FILE = CONFIG_FILE.parent / "tv.json"
# 访问码和凭据放一起：Docker 里把配置目录做成卷，重建容器后手机书签仍有效
TOKEN_FILE = CONFIG_FILE.parent / ".console_token"
DESKTOP_FILE = CONFIG_FILE.parent / ".console_desktop.json"

VIDEO_EXT = {
    ".mp4", ".mkv", ".avi", ".ts", ".m2ts", ".mov", ".wmv", ".flv",
    ".webm", ".mpg", ".mpeg", ".m4v",
}
IMAGE_EXT = {".jpg", ".jpeg", ".png", ".webp", ".bmp", ".gif"}

STATE = {"cfg": {}, "token": "", "lan": False, "port": 8765}
LOCK = threading.Lock()
CACHE: dict[tuple, tuple[float, object]] = {}
CACHE_TTL = 300.0
META_LOCK = threading.Lock()
META_CACHE: dict | None = None
# 桌面版控制面板要显示最近日志；windowed 打包时 stdout 可能为 None，所有输出走 say()
LOG_LINES: collections.deque[str] = collections.deque(maxlen=200)
# 桌面启动器注入：切换监听地址、退出程序、打开编辑器窗口
DESKTOP = {"restart": None, "quit": None, "open": None}

# 控制台一旦放到外网，访问码就是唯一一道门：连续输错就临时锁定，挡住暴力猜码。
# 经反向代理（UGREENlink / Cloudflare Tunnel）时用 X-Forwarded-For 区分真实客户端，
# 需要显式设置 KIDTV_TRUST_PROXY=1 才信任该头，避免被伪造绕过。
AUTH_FAILS: dict[str, list] = {}
AUTH_MAX_FAILS = 5
AUTH_LOCK_SEC = 300


def client_key(handler) -> str:
    if os.environ.get("KIDTV_TRUST_PROXY", "").lower() in ("1", "true", "yes"):
        xff = handler.headers.get("X-Forwarded-For", "")
        if xff:
            return xff.split(",")[0].strip()
    return handler.client_address[0]


def auth_blocked(key: str) -> bool:
    rec = AUTH_FAILS.get(key)
    if not rec:
        return False
    if rec[1] > time.time():
        return True
    # rec[1] == 0 表示「还没锁，正在累计失败次数」，必须保留计数；
    # 只有锁真的存在过且已过期，才清空重新开始。
    if rec[1]:
        AUTH_FAILS.pop(key, None)
    return False


def auth_failed(key: str) -> None:
    rec = AUTH_FAILS.setdefault(key, [0, 0.0])
    rec[0] += 1
    if rec[0] >= AUTH_MAX_FAILS:
        rec[1] = time.time() + AUTH_LOCK_SEC
        say(f"访问码连续输错 {rec[0]} 次，{key} 临时锁定 5 分钟")


def say(*args) -> None:
    text = " ".join(str(a) for a in args)
    LOG_LINES.append(time.strftime("%H:%M:%S ") + text)
    try:
        print(text, flush=True)
    except Exception:
        pass


class SmbError(Exception):
    pass


class ConflictError(Exception):
    def __init__(self, msg: str, current_hash: str = "", expected_hash: str = ""):
        super().__init__(msg)
        self.current_hash = current_hash
        self.expected_hash = expected_hash


# --------------------------------------------------------------------------- 配置

def blank_cfg() -> dict:
    return {
        "host": "", "port": 445, "user": "", "password": "",
        "share": "", "playlistShare": "data", "playlistPath": "curated/tv.json",
    }


def load_cfg() -> dict:
    src = CONFIG_FILE if CONFIG_FILE.exists() else EXAMPLE_FILE
    cfg = blank_cfg()
    try:
        raw = json.loads(src.read_text(encoding="utf-8"))
        for k in cfg:
            if k in raw and raw[k] not in (None, ""):
                cfg[k] = raw[k]
    except Exception as e:
        say(f"读取配置 {src.name} 失败：{e}")
    # 示例文件里的占位符不能当成真密码
    if str(cfg["password"]).startswith("YOUR_"):
        cfg["password"] = ""
    if str(cfg["user"]).startswith("YOUR_"):
        cfg["user"] = ""
    cfg["port"] = int(cfg.get("port") or 445)
    return cfg


def save_cfg(cfg: dict) -> None:
    payload = dict(cfg)
    CONFIG_FILE.parent.mkdir(parents=True, exist_ok=True)
    CONFIG_FILE.write_text(
        json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8"
    )


def current_cfg() -> dict:
    with LOCK:
        return dict(STATE["cfg"])


def load_template() -> dict:
    try:
        return json.loads(TEMPLATE_FILE.read_text(encoding="utf-8"))
    except Exception:
        return {"sections": []}


# --------------------------------------------------------------------------- SMB

def smb(cfg: dict) -> SMBConnection:
    if not cfg.get("host") or not cfg.get("user") or not cfg.get("password"):
        raise SmbError("还没填 NAS 地址 / 账号 / 密码，请点右上角「连接设置」")
    c = SMBConnection(
        cfg["user"], cfg["password"], "kidtv-console", "nas",
        domain="", use_ntlm_v2=True, is_direct_tcp=True,
    )
    try:
        ok = c.connect(cfg["host"], int(cfg.get("port") or 445), timeout=15)
    except Exception as e:
        raise SmbError(f"连不上 {cfg['host']}:445 —— {e}")
    if not ok:
        raise SmbError(f"{cfg['host']}:445 认证失败，检查账号密码 / SMB 服务是否开启")
    return c


def norm(path: str) -> str:
    """SMB 路径：以 / 开头、无尾斜杠；前端传相对路径也能用。"""
    p = (path or "").replace("\\", "/").strip()
    parts = [x for x in p.split("/") if x not in ("", ".", "..")]
    return "/" + "/".join(parts)


def rel(path: str) -> str:
    return norm(path).lstrip("/")


def is_video(name: str) -> bool:
    return pathlib.Path(name).suffix.lower() in VIDEO_EXT and not name.startswith(".")


def natural_key(s: str):
    # 全部转成字符串再比较，避免 "1集" / "A集" 混排时 int 与 str 不可比较
    return [t.zfill(24) if t.isdigit() else t.lower()
            for t in re.split(r"(\d+)", s)]


def clean_title(name: str) -> str:
    n = re.sub(r"【[^】]*】", "", name)
    n = n.split(" 20")[0].strip()
    return n or name


def list_path(cfg: dict, share: str, path: str, timeout: int = 25) -> list:
    c = smb(cfg)
    try:
        entries = c.listPath(share, norm(path), timeout=timeout)
        return [e for e in entries if e.filename not in (".", "..")
                and not e.filename.startswith(".") and e.filename != "@tmp"]
    except Exception as e:
        raise SmbError(f"列目录失败 {share}:{norm(path)} —— {e}")
    finally:
        c.close()


def cached(key: tuple, producer):
    now = time.time()
    hit = CACHE.get(key)
    if hit and now - hit[0] < CACHE_TTL:
        return hit[1]
    val = producer()
    CACHE[key] = (now, val)
    return val


def list_shares(cfg: dict) -> list[str]:
    def produce():
        c = smb(cfg)
        try:
            return [s.name for s in c.listShares(timeout=20)
                    if not s.name.endswith("$") and s.type == 0]
        except Exception as e:
            raise SmbError(f"列共享失败：{e}")
        finally:
            c.close()
    return cached(("shares", cfg["host"], cfg["user"]), produce)


def count_videos(cfg: dict, share: str, path: str, depth: int = 0) -> int:
    """递归 3 层数视频，与 App 的 listVideos 行为一致。"""
    if depth > 3:
        return 0
    n = 0
    for e in list_path(cfg, share, path):
        if e.isDirectory:
            n += count_videos(cfg, share, rel(norm(path) + "/" + e.filename), depth + 1)
        elif is_video(e.filename):
            n += 1
    return n


def meta_path(cfg: dict) -> str:
    p = norm(cfg.get("playlistPath") or "curated/tv.json")
    parent = p.rsplit("/", 1)[0] or "/"
    return parent + "/meta.json"


def invalidate_meta_cache() -> None:
    global META_CACHE
    with META_LOCK:
        META_CACHE = None


def _meta_tv_entry(text: str) -> dict:
    ver = ""
    try:
        ver = str(json.loads(text.lstrip("\ufeff")).get("configVersion") or "").strip()
    except Exception:
        pass
    return {
        "ver": ver,
        "sha256": text_sha256(text),
        "bytes": len(text.lstrip("\ufeff").encode("utf-8")),
    }


def _meta_learning_entry(text: str) -> dict:
    return {
        "sha256": text_sha256(text),
        "bytes": len(text.lstrip("\ufeff").encode("utf-8")),
    }


def _meta_control_entry(text: str, updated_at: str = "") -> dict:
    if not updated_at:
        try:
            updated_at = str(json.loads(text.lstrip("\ufeff")).get("updatedAt") or "").strip()
        except Exception:
            pass
    return {
        "updatedAt": updated_at,
        "sha256": text_sha256(text),
    }


def _auto_dir_key(folder: str) -> str:
    clean = (folder or "").strip().strip("/")
    return hashlib.sha256(clean.encode("utf-8")).hexdigest()[:16]


def _scan_auto_dirs(c, cfg: dict, tv_text: str | None) -> dict | None:
    """为 tv.json 里所有自动轮换目录计算视频列表指纹（不暴露路径/片名），便于电视免扫目录。"""
    v_share = str(cfg.get("share") or "").strip()
    if not tv_text or not v_share or not callable(getattr(c, "listPath", None)):
        return None
    try:
        root_obj = json.loads(tv_text.lstrip("\ufeff"))
    except Exception:
        return None
    folders: list[str] = []
    seen: set[str] = set()
    for sec in root_obj.get("sections") or []:
        if not isinstance(sec, dict):
            continue
        auto = sec.get("auto")
        if not isinstance(auto, dict):
            continue
        folder = str(auto.get("folder") or "").strip().strip("/")
        if folder and folder not in seen:
            seen.add(folder)
            folders.append(folder)
    if not folders:
        return {}

    def _collect_rel(base_folder: str) -> list[str]:
        rels: list[str] = []

        def walk(cur_dir: str, depth: int):
            if depth > 3 or len(rels) >= 800:
                return
            try:
                entries = c.listPath(v_share, norm(cur_dir), timeout=20)
            except Exception:
                return
            dirs: list[str] = []
            for e in entries:
                fn = e.filename
                if fn in (".", "..") or fn.startswith(".") or fn == "@tmp":
                    continue
                if e.isDirectory:
                    dirs.append(fn)
                elif is_video(fn) and not fn.lower().endswith(".bak"):
                    rels.append(f"{cur_dir}/{fn}")
                    if len(rels) >= 800:
                        return
            for dname in sorted(dirs):
                walk(f"{cur_dir}/{dname}", depth + 1)

        walk(base_folder, 0)
        rels.sort()
        return rels

    out: dict = {}
    for folder in folders:
        try:
            rels = _collect_rel(folder)
            if not rels:
                continue
            dir_sha = hashlib.sha256("\n".join(rels).encode("utf-8")).hexdigest()
            out[_auto_dir_key(folder)] = {"count": len(rels), "sha256": dir_sha}
        except Exception:
            pass
    return out


def _read_smb_json_text(c, share: str, path: str, timeout: int = 12) -> str | None:
    try:
        buf = io.BytesIO()
        c.retrieveFile(share, norm(path), buf, timeout=timeout)
        return buf.getvalue().decode("utf-8-sig")
    except Exception:
        return None


def update_meta(
    cfg: dict,
    *,
    tv_text: str | None = None,
    learning_text: str | None = None,
    control_text: str | None = None,
    control_updated_at: str = "",
    auto_dirs: dict | None = None,
    conn=None,
    persist_smb: bool = True,
):
    """更新内存 META_CACHE，并在需要时同步原子写入 data:curated/meta.json；返回可能重连后的 conn。"""
    global META_CACHE
    share = cfg.get("playlistShare") or "data"
    mpath = meta_path(cfg)

    seed: dict | None = None
    with META_LOCK:
        has_cache = META_CACHE is not None
    if not has_cache and persist_smb and conn is not None:
        raw_meta = _read_smb_json_text(conn, share, mpath, timeout=10)
        if raw_meta:
            try:
                parsed = json.loads(raw_meta)
                if isinstance(parsed, dict) and parsed.get("schema") == 1:
                    seed = parsed
            except Exception:
                pass

    with META_LOCK:
        cur = dict(META_CACHE) if META_CACHE is not None else (dict(seed) if seed else {"schema": 1})
        cur["schema"] = 1
        cur["updatedAt"] = int(time.time() * 1000)
        if tv_text is not None:
            cur["tv"] = _meta_tv_entry(tv_text)
        if learning_text is not None:
            cur["learning"] = _meta_learning_entry(learning_text)
        if control_text is not None:
            cur["control"] = _meta_control_entry(control_text, control_updated_at)
        if auto_dirs is not None:
            cur["autoDirs"] = auto_dirs
        META_CACHE = cur
        meta_bytes = (json.dumps(cur, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")

    if persist_smb and conn is not None:
        try:
            conn = _store_file_resilient(
                conn, share, mpath, meta_bytes, timeout=15, atomic=True, reconnect_fn=lambda: smb(cfg)
            )
        except Exception:
            pass
    return conn


def get_meta_manifest(cfg: dict) -> dict:
    """方案 B+C 核心：热路径直接从进程内存返回（0 磁盘 / 0 SMB I/O），仅容器冷启动首调初始化。"""
    global META_CACHE
    with META_LOCK:
        if META_CACHE is not None:
            return {"ok": True, **json.loads(json.dumps(META_CACHE))}

    if not cfg.get("host") or not cfg.get("user") or not cfg.get("password"):
        return {"ok": False, "error": "NAS 未配置"}

    share = cfg.get("playlistShare") or "data"
    mpath = meta_path(cfg)
    p = norm(cfg.get("playlistPath") or "curated/tv.json")
    parent = p.rsplit("/", 1)[0] or "/"

    c = smb(cfg)
    try:
        raw_meta = _read_smb_json_text(c, share, mpath, timeout=10)
        if raw_meta:
            try:
                parsed = json.loads(raw_meta)
                if isinstance(parsed, dict) and parsed.get("schema") == 1 and "tv" in parsed:
                    if "autoDirs" not in parsed and cfg.get("share"):
                        tv_text_bf = _read_smb_json_text(c, share, p, timeout=15)
                        ad = _scan_auto_dirs(c, cfg, tv_text_bf)
                        if ad is not None:
                            parsed["autoDirs"] = ad
                            meta_bytes = (json.dumps(parsed, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")
                            try:
                                c = _store_file_resilient(
                                    c, share, mpath, meta_bytes, timeout=15, atomic=True, reconnect_fn=lambda: smb(cfg)
                                )
                            except Exception:
                                pass
                    with META_LOCK:
                        META_CACHE = parsed
                        return {"ok": True, **json.loads(json.dumps(META_CACHE))}
            except Exception:
                pass

        # 首次没有 meta.json 时，一条连接扫一遍三个文件与自动轮换目录并落盘 meta.json
        tv_text = _read_smb_json_text(c, share, p, timeout=15)
        learning_text = _read_smb_json_text(c, share, LEARNING_PATH, timeout=12)
        control_text = _read_smb_json_text(c, share, parent + "/control.json", timeout=10)
        built: dict = {"schema": 1, "updatedAt": int(time.time() * 1000)}
        if tv_text is not None:
            built["tv"] = _meta_tv_entry(tv_text)
            ad = _scan_auto_dirs(c, cfg, tv_text)
            if ad is not None:
                built["autoDirs"] = ad
        if learning_text is not None:
            built["learning"] = _meta_learning_entry(learning_text)
        if control_text is not None:
            built["control"] = _meta_control_entry(control_text)
        with META_LOCK:
            META_CACHE = built
            meta_bytes = (json.dumps(built, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")
        try:
            c = _store_file_resilient(
                c, share, mpath, meta_bytes, timeout=15, atomic=True, reconnect_fn=lambda: smb(cfg)
            )
        except Exception:
            pass
        return {"ok": True, **json.loads(json.dumps(built))}
    finally:
        c.close()


def read_remote(cfg: dict) -> str:
    c = smb(cfg)
    try:
        buf = io.BytesIO()
        c.retrieveFile(cfg["playlistShare"], norm(cfg["playlistPath"]), buf, timeout=30)
        text = buf.getvalue().decode("utf-8-sig")
        update_meta(cfg, tv_text=text, persist_smb=False)
        return text
    except Exception as e:
        raise SmbError(f"读不到 {cfg['playlistShare']}:{norm(cfg['playlistPath'])} —— {e}")
    finally:
        c.close()


def validate_pin_fields(payload: dict) -> None:
    """校验并规范化家长 PIN 字段，强制仅允许 4~8 位数字。"""
    if "pin" in payload:
        raw = payload.get("pin")
        if not isinstance(raw, str) or not re.fullmatch(r"\d{4,8}", raw.strip()):
            raise SmbError("家长 PIN 必须是 4~8 位数字")
        payload["pin"] = raw.strip()
    sched = payload.get("schedule")
    if isinstance(sched, dict) and "pin" in sched and sched.get("pin") not in (None, ""):
        raw_sp = sched.get("pin")
        if not isinstance(raw_sp, str) or not re.fullmatch(r"\d{4,8}", raw_sp.strip()):
            raise SmbError("时段 PIN 必须是 4~8 位数字")
        sched["pin"] = raw_sp.strip()


def text_sha256(text: str) -> str:
    return hashlib.sha256(text.lstrip("\ufeff").encode("utf-8")).hexdigest()


def check_write_conflict(old_text: str | None, expected_base_hash: str, force: bool = False) -> None:
    if force or not expected_base_hash or old_text is None:
        return
    cur_hash = text_sha256(old_text)
    if cur_hash != expected_base_hash:
        raise ConflictError(
            f"NAS 上的 tv.json 已被另一端修改（远端 {cur_hash[:8]} ≠ 当前编辑基准 {expected_base_hash[:8]}），请先刷新或选择强制覆盖",
            current_hash=cur_hash,
            expected_hash=expected_base_hash,
        )


def _is_sharing_violation(err: Exception) -> bool:
    s = str(err).upper()
    return "0XC0000043" in s or "SHARING_VIOLATION" in s


def _smb2_rename_replace(c, share: str, old_path: str, new_path: str, timeout: int = 30) -> bool:
    """SMB2 原子替换改名（ReplaceIfExists=1），即使目标文件正被只读句柄占用也能成功替换。"""
    if not getattr(c, "is_using_smb2", False):
        return False
    try:
        import struct
        from smb.base import _PendingRequest
        from smb.smb2_constants import SMB2_INFO_FILE, SMB2_OPLOCK_LEVEL_NONE
        from smb.smb2_structs import (
            SMB2CloseRequest,
            SMB2CreateRequest,
            SMB2Message,
            SMB2SetInfoRequest,
        )
        from smb.smb_constants import (
            DELETE,
            FILE_NON_DIRECTORY_FILE,
            FILE_OPEN,
            FILE_READ_ATTRIBUTES,
            FILE_SHARE_DELETE,
            FILE_SHARE_READ,
            FILE_SHARE_WRITE,
            FILE_SYNCHRONOUS_IO_NONALERT,
            SEC_IMPERSONATE,
            SYNCHRONIZE,
        )
    except Exception:
        return False

    old_smb = norm(old_path).replace("/", "\\").strip("\\")
    new_smb = norm(new_path).replace("/", "\\").strip("\\")
    if share not in getattr(c, "connected_trees", {}):
        c.getAttributes(share, norm(old_path), timeout=timeout)
    tid = c.connected_trees[share]
    expiry = time.time() + timeout
    state: dict = {"done": False, "status": None, "err": None}

    def on_close(msg, **kw):
        state["done"] = True

    def on_rename(msg, **kw):
        state["status"] = msg.status
        cm = SMB2Message(SMB2CloseRequest(kw["fid"]))
        cm.tid = tid
        c._sendSMBMessage(cm)
        c.pending_requests[cm.mid] = _PendingRequest(
            cm.mid, int(expiry), on_close, lambda e: state.update(done=True, err=e), tid=tid
        )

    def on_open(msg, **kw):
        if msg.status != 0:
            state["status"] = msg.status
            state["done"] = True
            return
        fid = msg.payload.fid
        # SMB2_FILE_RENAME_INFO: ReplaceIfExists(1)=1, Reserved(7)=0, RootDirectory(8)=0, FileNameLength(4), FileName(UTF-16LE)
        data = b"\x01" + (b"\x00" * 15) + struct.pack("<I", len(new_smb) * 2) + new_smb.encode("UTF-16LE")
        mr = SMB2Message(
            SMB2SetInfoRequest(
                fid,
                additional_info=0,
                info_type=SMB2_INFO_FILE,
                file_info_class=0x0A,
                data=data,
            )
        )
        mr.tid = tid
        c._sendSMBMessage(mr)
        c.pending_requests[mr.mid] = _PendingRequest(
            mr.mid, int(expiry), on_rename, lambda e: state.update(done=True, err=e), tid=tid, fid=fid
        )

    mo = SMB2Message(
        SMB2CreateRequest(
            old_smb,
            file_attributes=0,
            access_mask=DELETE | FILE_READ_ATTRIBUTES | SYNCHRONIZE,
            share_access=FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
            oplock=SMB2_OPLOCK_LEVEL_NONE,
            impersonation=SEC_IMPERSONATE,
            create_options=FILE_SYNCHRONOUS_IO_NONALERT | FILE_NON_DIRECTORY_FILE,
            create_disp=FILE_OPEN,
        )
    )
    mo.tid = tid
    c._sendSMBMessage(mo)
    c.pending_requests[mo.mid] = _PendingRequest(
        mo.mid, int(expiry), on_open, lambda e: state.update(done=True, err=e), tid=tid
    )
    while not state["done"]:
        rem = expiry - time.time()
        if rem <= 0:
            break
        c._pollForNetBIOSPacket(min(1.0, max(0.05, rem)))
    if state["err"] is not None:
        raise state["err"]
    return state["done"] and state["status"] == 0


def _store_file_resilient(
    c,
    share: str,
    path: str,
    payload: bytes,
    *,
    timeout: int = 40,
    atomic: bool = True,
    retries: int = 4,
    sleep_fn=time.sleep,
    reconnect_fn=None,
):
    """稳健写入 SMB 文件：优先写同目录 .tmp 再 SMB2 ReplaceIfExists=1 原子替换，遇 0xC0000043 自动短退避重试；返回当前可用的 SMB 连接。"""
    delays = (0.3, 0.7, 1.2)
    can_atomic = atomic and (
        getattr(c, "is_using_smb2", False) or callable(getattr(c, "rename", None))
    )
    clean_path = norm(path)
    parts = clean_path.rsplit("/", 1)
    tmp_path = (f"{parts[0]}/.{parts[1]}.tmp" if len(parts) == 2 and parts[0] else f"/.{parts[-1]}.tmp")

    def close_quietly(conn):
        try:
            if conn is not None and callable(getattr(conn, "close", None)):
                conn.close()
        except Exception:
            pass

    def reset_conn(conn):
        if reconnect_fn is None:
            return conn
        close_quietly(conn)
        return reconnect_fn()

    def cleanup_tmp(conn):
        try:
            if callable(getattr(conn, "deleteFiles", None)):
                conn.deleteFiles(share, tmp_path, timeout=10)
        except Exception:
            pass

    last_err: Exception | None = None
    for attempt in range(max(1, retries)):
        try:
            if can_atomic:
                c.storeFile(share, tmp_path, io.BytesIO(payload), timeout=timeout)
                if callable(getattr(c, "getAttributes", None)):
                    attrs = c.getAttributes(share, tmp_path, timeout=min(timeout, 15))
                    if getattr(attrs, "file_size", len(payload)) != len(payload):
                        cleanup_tmp(c)
                        raise SmbError(
                            f"临时文件写入不完整（{getattr(attrs, 'file_size', -1)} / {len(payload)} 字节），已保护原文件不被覆盖"
                        )
                replaced = False
                try:
                    if getattr(c, "is_using_smb2", False):
                        replaced = _smb2_rename_replace(c, share, tmp_path, clean_path, timeout=timeout)
                    elif callable(getattr(c, "rename", None)):
                        c.rename(share, tmp_path, clean_path)
                        replaced = True
                except Exception:
                    replaced = False
                if replaced:
                    return c
                # 原始 SMB2 包收发失败或未完成时，先重置连接，绝不在同一条可能失步的 socket 上继续读写
                c = reset_conn(c)
                try:
                    c.storeFile(share, clean_path, io.BytesIO(payload), timeout=timeout)
                    return c
                finally:
                    cleanup_tmp(c)
            else:
                c.storeFile(share, path, io.BytesIO(payload), timeout=timeout)
                return c
        except Exception as e:
            last_err = e
            if _is_sharing_violation(e) and attempt + 1 < retries:
                c = reset_conn(c)
                sleep_fn(delays[min(attempt, len(delays) - 1)])
                continue
            raise
    if last_err is not None:
        raise last_err
    return c


def write_remote(
    cfg: dict, text: str, expected_base_hash: str = "", force: bool = False
) -> tuple[str, str]:
    share = cfg["playlistShare"]
    path = norm(cfg["playlistPath"])
    parent = path.rsplit("/", 1)[0] or "/"
    c = smb(cfg)
    try:
        try:
            c.createDirectory(share, parent)
        except Exception:
            pass  # 已存在
        old_bytes: bytes | None = None
        try:
            old = io.BytesIO()
            c.retrieveFile(share, path, old, timeout=20)
            old_bytes = old.getvalue()
        except Exception:
            pass
        if old_bytes is not None:
            old_text = old_bytes.decode("utf-8-sig")
            check_write_conflict(old_text, expected_base_hash, force=force)
            # 仅当旧文件本身是合法 JSON 时才覆盖 tv.backup.json，防止坏文件冲掉好备份
            try:
                json.loads(old_text)
                c = _store_file_resilient(
                    c,
                    share,
                    parent + "/tv.backup.json",
                    old_bytes,
                    timeout=30,
                    atomic=False,
                    reconnect_fn=lambda: smb(cfg),
                )
            except Exception:
                pass
        payload = text.encode("utf-8")
        c = _store_file_resilient(
            c, share, path, payload, timeout=40, atomic=True, reconnect_fn=lambda: smb(cfg)
        )
        back = io.BytesIO()
        c.retrieveFile(share, path, back, timeout=30)
        if len(back.getvalue()) != len(payload):
            raise SmbError("回读校验不一致，请检查 NAS 空间 / 权限")
        auto_dirs = _scan_auto_dirs(c, cfg, text)
        c = update_meta(cfg, tv_text=text, auto_dirs=auto_dirs, conn=c, persist_smb=True)
        return (
            f"已写入 {share}:{path}（{len(payload)} 字节，旧文件已备份为 tv.backup.json）",
            text_sha256(text),
        )
    except (ConflictError, SmbError):
        raise
    except Exception as e:
        if _is_sharing_violation(e):
            raise SmbError("写入失败：NAS 上的 tv.json 正被电视或其它设备短暂占用（0xC0000043），请 2 秒后再点一次保存")
        raise SmbError(f"写入失败：{e}")
    finally:
        c.close()


_TZ_CN = datetime.timezone(datetime.timedelta(hours=8))


def make_config_version() -> str:
    # 显式使用东八区，避免精简 Docker 镜像缺少 tzdata 时退回 UTC
    return datetime.datetime.now(_TZ_CN).strftime("%Y-%m-%d %H:%M:%S")


def compute_sync_status(
    tv_hash: str,
    learning_hash: str,
    ack: dict | None,
    nas_config_version: str = "",
) -> dict:
    ack = ack if isinstance(ack, dict) else None
    ack_tv = str((ack or {}).get("tvHash") or "")
    ack_learn = str((ack or {}).get("learningHash") or "")
    tv_synced = bool(ack and tv_hash and ack_tv == tv_hash)
    learning_synced = bool(ack and (not learning_hash or ack_learn == learning_hash))
    return {
        "tvHash": tv_hash,
        "learningHash": learning_hash,
        "ack": ack,
        "tvSynced": tv_synced,
        "learningSynced": learning_synced,
        "synced": bool(tv_synced and learning_synced),
        "appliedAt": str((ack or {}).get("appliedAt") or ""),
        "versionName": str((ack or {}).get("versionName") or ""),
        "versionCode": int((ack or {}).get("versionCode") or 0),
        "nasConfigVersion": nas_config_version,
        "tvConfigVersion": str((ack or {}).get("configVersion") or ""),
    }


def read_sync_status(cfg: dict) -> dict:
    share = cfg.get("playlistShare") or "data"
    p = norm(cfg.get("playlistPath") or "curated/tv.json")
    parent = p.rsplit("/", 1)[0] or "/"
    c = smb(cfg)
    tv_hash = ""
    learning_hash = ""
    nas_cfg_ver = ""
    ack = None
    try:
        def _read(rel_path: str) -> str | None:
            try:
                buf = io.BytesIO()
                c.retrieveFile(share, rel_path, buf, timeout=15)
                return buf.getvalue().decode("utf-8-sig")
            except Exception:
                return None

        tv_txt = _read(p)
        if tv_txt is not None:
            tv_hash = text_sha256(tv_txt)
            try:
                nas_cfg_ver = str(json.loads(tv_txt).get("configVersion") or "")
            except Exception:
                nas_cfg_ver = ""
        learn_txt = _read(parent + "/learning.json")
        if learn_txt and learn_txt.strip():
            learning_hash = text_sha256(learn_txt)
        ack_txt = _read(parent + "/tv.ack.json")
        if ack_txt:
            try:
                ack = json.loads(ack_txt)
            except Exception:
                ack = None
    finally:
        c.close()
    return {"ok": True, **compute_sync_status(tv_hash, learning_hash, ack, nas_cfg_ver)}


_CARD_TYPE_LABELS = {
    "word": "英语单词",
    "text": "汉字识字",
    "poem": "唐诗",
    "pinyin": "拼音",
    "art": "名画",
}


def _card_id(c: dict) -> str:
    cid = str(c.get("id") or "").strip()
    if cid:
        return cid
    t = str(c.get("type") or "text").strip().lower()
    title = re.sub(r"\s+", "_", str(c.get("title") or "").strip().lower())
    return f"{t}_{title}"


def _fmt_ts_ms(ts_ms: int) -> str:
    if not ts_ms or ts_ms <= 0:
        return ""
    try:
        dt_obj = datetime.datetime.fromtimestamp(ts_ms / 1000.0, tz=_TZ_CN)
        return dt_obj.strftime("%Y-%m-%d %H:%M")
    except Exception:
        return ""


def compute_daily_log(
    daily_log_obj: dict | None,
    state_obj: dict | None = None,
    now_ms: int | None = None,
    pinyin_enabled: bool = False,
) -> dict:
    """汇总每日学习记录（data:curated/daily_log.json + state.json 观看时长兜底）。"""
    now_ms = int(now_ms if now_ms is not None else time.time() * 1000)
    today_date = datetime.datetime.fromtimestamp(now_ms / 1000.0, tz=_TZ_CN).date()
    today_str = today_date.strftime("%Y-%m-%d")

    raw_days = (daily_log_obj or {}).get("days")
    if not isinstance(raw_days, dict):
        raw_days = {}
    updated_at = int((daily_log_obj or {}).get("updatedAt") or 0)
    longs = (state_obj or {}).get("longs") or {}
    raw_stamps = (state_obj or {}).get("stamps") or []
    stamps_set = {
        s.strip() for s in raw_stamps
        if isinstance(s, str) and re.fullmatch(r"\d{4}-\d{2}-\d{2}", s.strip())
    }

    def _norm_cards(arr) -> list[dict]:
        out = []
        if not isinstance(arr, list):
            return out
        for it in arr:
            if not isinstance(it, dict):
                continue
            title = str(it.get("title") or "").strip()
            if not title:
                continue
            out.append({
                "id": str(it.get("id") or ""),
                "title": title,
                "outcome": str(it.get("outcome") or ""),
            })
        return out

    def _norm_videos(arr) -> list[dict]:
        out = []
        if not isinstance(arr, list):
            return out
        for it in arr:
            if not isinstance(it, dict):
                continue
            title = str(it.get("title") or "").strip()
            if not title:
                continue
            out.append({
                "key": str(it.get("key") or ""),
                "title": title,
            })
        return out

    def _build_day(day_key: str, raw: dict | None) -> dict:
        r = raw if isinstance(raw, dict) else {}
        words = _norm_cards(r.get("words"))
        hanzi = _norm_cards(r.get("hanzi"))
        pinyin = _norm_cards(r.get("pinyin"))
        videos = _norm_videos(r.get("videos"))
        poems = _norm_cards(r.get("poems"))
        arts = _norm_cards(r.get("arts"))
        word_done = bool(r.get("wordDone"))
        hanzi_done = bool(r.get("hanziDone"))
        pinyin_done = bool(r.get("pinyinDone"))
        video_done = bool(r.get("videoDone"))
        poem_done = bool(r.get("poemDone"))
        watch_ms = max(
            int(r.get("watchMs") or 0),
            int(longs.get(f"watch_{day_key}") or 0),
        )
        ext_watch_ms = min(watch_ms, max(0, int(longs.get(f"ext_{day_key}") or 0)))
        video_count = max(len(videos), int(longs.get(f"vids_{day_key}") or 0))
        stamped = day_key in stamps_set
        has_activity = bool(
            words or hanzi or pinyin or videos or poems or arts
            or word_done or hanzi_done or pinyin_done or video_done or poem_done
        )
        need_pinyin = pinyin_enabled and (day_key == today_str or bool(pinyin) or pinyin_done)
        if word_done and hanzi_done and video_done and poem_done and (not need_pinyin or pinyin_done):
            status = "complete"
        elif has_activity:
            status = "partial"
        else:
            status = "none"
        return {
            "day": day_key,
            "status": status,
            "words": words,
            "hanzi": hanzi,
            "pinyin": pinyin,
            "videos": videos,
            "poems": poems,
            "arts": arts,
            "wordDone": word_done,
            "hanziDone": hanzi_done,
            "pinyinDone": pinyin_done,
            "videoDone": video_done,
            "poemDone": poem_done,
            "stamped": stamped,
            "videoCount": video_count,
            "watchMs": watch_ms,
            "watchMin": int(watch_ms // 60000),
            "extWatchMs": ext_watch_ms,
            "extWatchMin": int(ext_watch_ms // 60000),
        }

    days_map: dict[str, dict] = {}
    for d, raw in raw_days.items():
        if isinstance(d, str) and len(d) == 10:
            days_map[d] = _build_day(d, raw)
    # 同步补充 state.json 中有看片时长或打卡印章但无学习记录的日期
    for k in longs.keys():
        if isinstance(k, str) and k.startswith("watch_") and len(k) == 16:
            d = k[6:]
            if d not in days_map:
                days_map[d] = _build_day(d, None)
    for d in stamps_set:
        if d not in days_map:
            days_map[d] = _build_day(d, None)

    recent30 = []
    c_cnt = p_cnt = n_cnt = 0
    for i in range(30):
        d = (today_date - datetime.timedelta(days=i)).strftime("%Y-%m-%d")
        rec = days_map.get(d) or _build_day(d, None)
        days_map[d] = rec
        recent30.append(rec)
        if rec["status"] == "complete":
            c_cnt += 1
        elif rec["status"] == "partial":
            p_cnt += 1
        else:
            n_cnt += 1

    def _calc_streak(day_set: set[str]) -> int:
        if not day_set:
            return 0
        cur = today_date if today_str in day_set else (today_date - datetime.timedelta(days=1))
        n = 0
        while cur.strftime("%Y-%m-%d") in day_set:
            n += 1
            cur -= datetime.timedelta(days=1)
        return n

    def _calc_best_streak(day_set: set[str]) -> int:
        parsed = []
        for s in sorted(day_set):
            try:
                parsed.append(datetime.date.fromisoformat(s))
            except ValueError:
                pass
        if not parsed:
            return 0
        best = cur = 1
        for i in range(1, len(parsed)):
            cur = cur + 1 if (parsed[i] - parsed[i - 1]).days == 1 else 1
            if cur > best:
                best = cur
        return best

    complete_days = {d for d, rec in days_map.items() if rec["status"] == "complete"}
    return {
        "today": today_str,
        "updatedAt": updated_at,
        "updatedAtText": _fmt_ts_ms(updated_at),
        "stats30": {"complete": c_cnt, "partial": p_cnt, "none": n_cnt},
        "studyStreakDays": _calc_streak(complete_days),
        "checkInWall": {
            "totalDays": len(stamps_set),
            "streakDays": _calc_streak(stamps_set),
            "bestStreakDays": _calc_best_streak(stamps_set),
            "todayStamped": today_str in stamps_set,
            "recentStamps": sorted(stamps_set)[-30:],
        },
        "recent30": recent30,
        "days": days_map,
    }


def compute_learning_report(
    tv_obj: dict | None,
    learning_obj: dict | None,
    state_obj: dict | None,
    now_ms: int | None = None,
    daily_log_obj: dict | None = None,
) -> dict:
    """汇总四类学情掌握度、薄弱项与近 7 天新掌握（与电视端 StudyReportMath 口径一致）。"""
    now_ms = int(now_ms if now_ms is not None else time.time() * 1000)
    today_date = datetime.datetime.fromtimestamp(now_ms / 1000.0, tz=_TZ_CN).date()
    today_num = int(today_date.strftime("%Y%m%d"))
    cutoff_ms = now_ms - 7 * 24 * 3600 * 1000

    custom = ((tv_obj or {}).get("learning") or {}).get("custom") or []
    custom = [c for c in custom if isinstance(c, dict) and str(c.get("title") or "").strip()]
    online_cards = (learning_obj or {}).get("cards") or []
    online_words = [
        c for c in online_cards
        if isinstance(c, dict) and str(c.get("type") or "") == "word" and str(c.get("title") or "").strip()
    ]

    custom_words = [c for c in custom if str(c.get("type") or "") == "word"]
    custom_pinyin = [c for c in custom if str(c.get("type") or "") == "pinyin"]
    pinyin_enabled = bool(((tv_obj or {}).get("features") or {}).get("pinyinCheckIn", False))
    pools = [
        ("word", custom_words if custom_words else online_words),
        ("text", [c for c in custom if str(c.get("type") or "") == "text"]),
    ]
    if custom_pinyin:
        pools.append(("pinyin", custom_pinyin))
    pools.extend([
        ("poem", [c for c in custom if str(c.get("type") or "") == "poem"]),
        ("art", [c for c in custom if str(c.get("type") or "") == "art"]),
    ])

    longs = (state_obj or {}).get("longs") or {}
    saved_at = int((state_obj or {}).get("savedAt") or 0)

    by_type = []
    all_items = []
    weak_items = []
    recent_mastered = []

    for ctype, clist in pools:
        label = _CARD_TYPE_LABELS[ctype]
        m_cnt = l_cnt = d_cnt = u_cnt = 0
        for c in clist:
            cid = _card_id(c)
            ltag = int(longs.get(f"ltag_{cid}") or 0)
            ltag_ts = int(longs.get(f"ltag_ts_{cid}") or 0)
            lstage = int(longs.get(f"lstage_{cid}") or 0)
            ldue = int(longs.get(f"ldue_{cid}") or 0)

            if ltag == 1 or lstage >= 4:
                status = "mastered"
                m_cnt += 1
            elif ltag == -1:
                status = "learning"
                l_cnt += 1
            elif lstage > 0 and 0 < ldue <= today_num:
                status = "due"
                d_cnt += 1
            else:
                status = "unmarked"
                u_cnt += 1

            row = {
                "id": cid,
                "type": ctype,
                "typeLabel": label,
                "title": str(c.get("title") or ""),
                "sub": str(c.get("sub") or ""),
                "note": str(c.get("note") or ""),
                "status": status,
                "stage": lstage,
                "ts": ltag_ts,
                "timeText": _fmt_ts_ms(ltag_ts),
            }
            all_items.append(row)
            if status in ("learning", "due"):
                weak_items.append(row)
            elif status == "mastered" and cutoff_ms <= ltag_ts <= now_ms:
                recent_mastered.append(row)

        total = len(clist)
        pct = int(m_cnt * 100 / total) if total > 0 else 0
        by_type.append({
            "type": ctype,
            "label": label,
            "total": total,
            "mastered": m_cnt,
            "learning": l_cnt,
            "due": d_cnt,
            "unmarked": u_cnt,
            "percent": pct,
        })

    weak_items.sort(key=lambda x: (0 if x["status"] == "learning" else 1, x["stage"], x["type"]))
    recent_mastered.sort(key=lambda x: x["ts"], reverse=True)

    tot = sum(x["total"] for x in by_type)
    tot_m = sum(x["mastered"] for x in by_type)
    tot_l = sum(x["learning"] for x in by_type)
    tot_d = sum(x["due"] for x in by_type)
    tot_u = sum(x["unmarked"] for x in by_type)

    return {
        "ok": True,
        "savedAt": saved_at,
        "savedAtText": _fmt_ts_ms(saved_at),
        "summary": {
            "total": tot,
            "mastered": tot_m,
            "learning": tot_l,
            "due": tot_d,
            "unmarked": tot_u,
            "percent": int(tot_m * 100 / tot) if tot > 0 else 0,
        },
        "byType": by_type,
        "weakItems": weak_items,
        "recentMastered": recent_mastered,
        "items": all_items,
        "dailyLog": compute_daily_log(daily_log_obj, state_obj, now_ms, pinyin_enabled=pinyin_enabled),
    }


def read_learning_report(cfg: dict) -> dict:
    share = cfg.get("playlistShare") or "data"
    p = norm(cfg.get("playlistPath") or "curated/tv.json")
    parent = p.rsplit("/", 1)[0] or "/"
    c = smb(cfg)
    try:
        def _read_json(rel_path: str):
            try:
                buf = io.BytesIO()
                c.retrieveFile(share, rel_path, buf, timeout=15)
                return json.loads(buf.getvalue().decode("utf-8-sig"))
            except Exception:
                return None

        tv_obj = _read_json(p)
        learning_obj = _read_json(parent + "/learning.json")
        state_obj = _read_json(parent + "/state.json")
        daily_log_obj = _read_json(parent + "/daily_log.json")
        return compute_learning_report(tv_obj, learning_obj, state_obj, daily_log_obj=daily_log_obj)
    finally:
        c.close()


# --------------------------------------------------------------------------- 远程控制卡（OPT-06）
# control.json 与 tv.json 同目录同共享，但**是独立文件**：家长改指令碰不坏片单。
# 电视端每 15 秒读一次，执行后写 control.ack.json 回执，网页据此显示「已生效」。

def control_paths(cfg: dict) -> tuple[str, str, str]:
    p = norm(cfg.get("playlistPath") or "curated/tv.json")
    parent = p.rsplit("/", 1)[0] or "/"
    return (cfg.get("playlistShare") or "data",
            parent + "/control.json", parent + "/control.ack.json")


def _now_iso() -> str:
    t = time.localtime()
    off = time.strftime("%z", t) or "+0000"
    # 带毫秒：家长 1 秒内连点「锁屏」「解除」，两条 updatedAt 也必须不同
    ms = f".{int(time.time() * 1000) % 1000:03d}"
    return time.strftime("%Y-%m-%dT%H:%M:%S", t) + ms + off[:3] + ":" + off[3:]


def read_control(cfg: dict) -> dict:
    share, cpath, apath = control_paths(cfg)
    out = {"ok": True, "path": f"{share}:{cpath}", "control": None, "ack": None}
    c = smb(cfg)
    try:
        for key, p in (("control", cpath), ("ack", apath)):
            try:
                buf = io.BytesIO()
                c.retrieveFile(share, p, buf, timeout=20)
                raw_txt = buf.getvalue().decode("utf-8-sig")
                out[key] = json.loads(raw_txt)
                if key == "control":
                    update_meta(cfg, control_text=raw_txt, persist_smb=False)
            except Exception:
                pass   # 文件还没建、或写坏了，都当「没有」，不阻断页面
    finally:
        c.close()
    return out


def write_control(cfg: dict, incoming: dict) -> dict:
    share, cpath, _ = control_paths(cfg)
    clean = {
        "lockNow": bool(incoming.get("lockNow")),
        "addMinutes": max(0, min(240, int(incoming.get("addMinutes") or 0))),
        "pauseNow": bool(incoming.get("pauseNow")),
        # 每次发送都换新值：电视端按 updatedAt 幂等去重，不改就永远不会再执行一次
        "updatedAt": _now_iso(),
    }
    text = json.dumps(clean, ensure_ascii=False, indent=2) + "\n"
    payload = text.encode("utf-8")
    c = smb(cfg)
    try:
        parent = cpath.rsplit("/", 1)[0] or "/"
        try:
            c.createDirectory(share, parent)
        except Exception:
            pass
        c = _store_file_resilient(
            c, share, cpath, payload, timeout=30, atomic=True, reconnect_fn=lambda: smb(cfg)
        )
        c = update_meta(
            cfg, control_text=text, control_updated_at=clean["updatedAt"], conn=c, persist_smb=True
        )
    except Exception as e:
        raise SmbError(f"写 control.json 失败：{e}")
    finally:
        c.close()
    return {"ok": True, "control": clean,
            "message": f"已写入 {share}:{cpath}，等待电视回执（最长 15 秒）"}


# --------------------------------------------------------------------------- 业务

def browse(cfg: dict, share: str, path: str) -> dict:
    path = norm(path)
    entries = list_path(cfg, share, path)
    dirs, files = [], []
    for e in entries:
        full = rel(path + "/" + e.filename)
        if e.isDirectory:
            dirs.append({"name": e.filename, "path": full})
        elif is_video(e.filename) or pathlib.Path(e.filename).suffix.lower() in IMAGE_EXT:
            files.append({
                "name": e.filename, "path": full,
                "size": int(getattr(e, "file_size", 0) or 0),
                "video": is_video(e.filename),
            })
    dirs.sort(key=lambda x: natural_key(x["name"]))
    files.sort(key=lambda x: natural_key(x["name"]))
    return {
        "ok": True, "share": share, "path": rel(path),
        "parent": rel(path.rsplit("/", 1)[0]) if path != "/" else "",
        "dirs": dirs, "files": files,
    }


def scan(cfg: dict, share: str, path: str) -> dict:
    """把当前目录下每个子文件夹做成一张卡片；没有子文件夹时把当前层的视频逐集列出。"""
    path = norm(path)
    entries = list_path(cfg, share, path)
    subdirs = [e for e in entries if e.isDirectory]
    items = []
    if subdirs:
        for d in sorted(subdirs, key=lambda x: natural_key(x.filename)):
            items.append({
                "title": clean_title(d.filename),
                "folder": rel(path + "/" + d.filename),
                "subtitle": "",
            })
    else:
        for f in sorted([e for e in entries if is_video(e.filename)],
                        key=lambda x: natural_key(x.filename)):
            items.append({
                "title": clean_title(f.filename.rsplit(".", 1)[0]),
                "file": rel(path + "/" + f.filename),
            })
    return {"ok": True, "items": items, "mode": "folders" if subdirs else "files"}


def list_episodes(cfg: dict, share: str, folder: str) -> list[dict]:
    folder = norm(folder)
    entries = list_path(cfg, share, folder)
    items = []
    for f in sorted([e for e in entries if is_video(e.filename)],
                    key=lambda x: natural_key(x.filename)):
        full = rel(folder + "/" + f.filename)
        items.append({
            "id": "p:" + full,
            "title": clean_title(f.filename.rsplit(".", 1)[0]),
            "file": full,
        })
    return items


LEARNING_PATH = "curated/learning.json"
LEARNING_AUDIO_DIR = "curated/learning/audio"
LEARNING_IMAGE_DIR = "curated/learning/images"


def ensure_smb_dirs(c: SMBConnection, share: str, folder: str):
    """逐级确保 SMB 目录存在，已存在时静默跳过。"""
    cur = ""
    for part in norm(folder).strip("/").split("/"):
        if not part:
            continue
        cur = f"{cur}/{part}" if cur else part
        try:
            c.createDirectory(share, cur)
        except Exception:
            pass


def safe_card_id(card: dict) -> str:
    cid = str(card.get("id") or "").strip()
    if not cid:
        t = str(card.get("type") or "word").strip().lower()
        title = re.sub(r"\s+", "_", str(card.get("title") or "").strip().lower())
        cid = f"{t}_{title}"
    return re.sub(r"[^a-zA-Z0-9_\-]", "_", cid) or "card"


def generate_word_mp3(text: str, lang: str = "en") -> bytes | None:
    """拉取单段英文或中文语音 mp3（失败静默返回 None，TV 端还有本地 TTS 兜底）。"""
    word = (text or "").strip()
    if not word:
        return None
    import urllib.request
    q = urllib.parse.quote(word)
    if lang == "zh":
        urls = [
            f"https://dict.youdao.com/dictvoice?audio={q}&le=zh",
            f"https://dict.youdao.com/dictvoice?audio={q}&type=2",
            f"https://translate.google.com/translate_tts?ie=UTF-8&q={q}&tl=zh-CN&client=tw-ob",
        ]
    else:
        urls = [
            f"https://dict.youdao.com/dictvoice?audio={q}&type=2",
            f"https://translate.google.com/translate_tts?ie=UTF-8&q={q}&tl=en&client=tw-ob",
        ]
    for url in urls:
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
            with urllib.request.urlopen(req, timeout=5) as resp:
                data = resp.read()
            if len(data) > 256 and (data[:3] == b"ID3" or (data[0] == 0xFF and (data[1] & 0xE0) == 0xE0)):
                return data
        except Exception:
            pass
    return None


def _strip_id3(b: bytes) -> bytes:
    if len(b) > 10 and b[:3] == b"ID3":
        sz = ((b[6] & 0x7F) << 21) | ((b[7] & 0x7F) << 14) | ((b[8] & 0x7F) << 7) | (b[9] & 0x7F)
        b = b[10 + sz:]
    if len(b) > 128 and b[-128:-125] == b"TAG":
        b = b[:-128]
    return b


def _silence_1s_like(frame_hdr: bytes) -> bytes:
    """按给定 4 字节 MPEG-2 L3 帧头（如 fff3e4c4）构造约 1 秒合法静音帧。"""
    if len(frame_hdr) < 4 or frame_hdr[0] != 0xFF or (frame_hdr[1] & 0xFE) != 0xF2:
        return b""
    sr_idx = (frame_hdr[2] >> 2) & 0x03
    br_idx = (frame_hdr[2] >> 4) & 0x0F
    sr_tbl = [22050, 24000, 16000]
    br_tbl = [0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160]
    if sr_idx >= 3 or br_idx == 0 or br_idx >= len(br_tbl):
        return b""
    sr = sr_tbl[sr_idx]
    br = br_tbl[br_idx] * 1000
    clean_hdr = bytes([frame_hdr[0], frame_hdr[1], frame_hdr[2] & 0xFD, frame_hdr[3]])  # pad=0
    frame_len = (72 * br) // sr
    if frame_len <= 4:
        return b""
    frame_ms = 576 * 1000.0 / sr
    n_frames = max(1, round(1000.0 / frame_ms))
    one_frame = clean_hdr + (b"\x00" * (frame_len - 4))
    return one_frame * n_frames


def _split_zh_note(note: str) -> tuple[str, str]:
    """把 '苹果 · 我吃一个苹果。' 拆成 (单词中文, 例句中文)。"""
    raw = (note or "").strip()
    if not raw:
        return "", ""
    for sep in ("·", "|", "\n"):
        if sep in raw:
            a, b = raw.split(sep, 1)
            return a.strip(), b.strip()
    return raw, ""


def generate_word_and_sentence_mp3(word: str, sentence: str = "", note: str = "") -> bytes | None:
    """生成「英文词 + 1s + 中文词 + 1s + 英文例句 + 1s + 中文例句」mp3（纯 Python 静音帧拼接）。"""
    w = (word or "").strip()
    s = (sentence or "").strip()
    if not w:
        return None
    zh_w, zh_s = _split_zh_note(note)

    segs: list[tuple[str, str]] = [(f"{w}.", "en")]
    if zh_w:
        segs.append((f"{zh_w}。", "zh"))
    if s:
        segs.append((s, "en"))
    if zh_s:
        segs.append((zh_s, "zh"))

    if len(segs) == 1:
        return generate_word_mp3(w, "en")

    frames_list: list[bytes] = []
    for txt, lang in segs:
        raw = generate_word_mp3(txt, lang)
        if not raw:
            continue
        f = _strip_id3(raw)
        if len(f) >= 4:
            frames_list.append(f)

    if not frames_list:
        return None
    if len(frames_list) == 1:
        return frames_list[0]

    # 统一取同一采样率（24kHz MPEG-2 L3）片段用 1s 静音串联
    base_sr_bits = frames_list[0][2] & 0x0C
    out = bytearray(frames_list[0])
    for nxt in frames_list[1:]:
        if (nxt[2] & 0x0C) == base_sr_bits and nxt[1] == frames_list[0][1]:
            gap = _silence_1s_like(out[:4])
            if gap:
                out.extend(gap)
        out.extend(nxt)
    return bytes(out)


def read_learning_data(cfg: dict) -> dict:
    share = cfg.get("playlistShare") or "data"
    try:
        c = smb(cfg)
        buf = io.BytesIO()
        try:
            c.retrieveFile(share, LEARNING_PATH, buf, timeout=10)
            text = buf.getvalue().decode("utf-8")
            data = json.loads(text)
            if "dailyWordCount" not in data:
                data["dailyWordCount"] = 10
            update_meta(cfg, learning_text=text, persist_smb=False)
            return {"ok": True, "data": data, "source": "nas"}
        finally:
            c.close()
    except Exception:
        local = BUNDLE / "dist" / "learning" / "learning.json"
        if local.exists():
            try:
                data = json.loads(local.read_text(encoding="utf-8"))
                if "dailyWordCount" not in data:
                    data["dailyWordCount"] = 10
                return {"ok": True, "data": data, "source": "local"}
            except Exception:
                pass
        return {"ok": True, "data": {"version": 2, "dailyWordCount": 10, "cards": []}, "source": "empty"}


def save_learning_data(cfg: dict, payload: dict) -> dict:
    share = cfg.get("playlistShare") or "data"
    cards = payload.get("cards") if isinstance(payload, dict) else []
    if not isinstance(cards, list):
        cards = []
    daily_count = max(1, min(50, int(payload.get("dailyWordCount") or 10))) if isinstance(payload, dict) else 10

    c = smb(cfg)
    generated_mp3 = 0
    try:
        ensure_smb_dirs(c, share, LEARNING_AUDIO_DIR)
        try:
            existing_audio = {
                f.filename for f in c.listPath(share, LEARNING_AUDIO_DIR)
                if not f.isDirectory
            }
        except Exception:
            existing_audio = set()

        for card in cards:
            if not isinstance(card, dict):
                continue
            cid = safe_card_id(card)
            card["id"] = cid
            if card.get("type") == "word":
                word = str(card.get("title") or "").strip()
                lines = card.get("lines") or []
                sent = str(lines[0] if isinstance(lines, list) and lines else lines).strip()
                note = str(card.get("note") or "").strip()
                tts_full = f"{word}. {sent}".strip() if sent else word
                if tts_full and not card.get("ttsText"):
                    card["ttsText"] = tts_full
                cur_audio = str(card.get("audio") or "").strip()
                expected_name = f"{cid}.mp3"
                # 仅当指向本目录且文件真实存在且非显式重生成时跳过
                has_real_file = (
                    cur_audio == f"{LEARNING_AUDIO_DIR}/{expected_name}"
                    and expected_name in existing_audio
                    and not card.pop("regenAudio", False)
                )
                if not has_real_file and word:
                    mp3 = generate_word_and_sentence_mp3(word, sent, note)
                    if mp3:
                        audio_rel = f"{LEARNING_AUDIO_DIR}/{expected_name}"
                        c.storeFile(share, audio_rel, io.BytesIO(mp3), timeout=15)
                        card["audio"] = audio_rel
                        existing_audio.add(expected_name)
                        generated_mp3 += 1

        out = {
            "version": int(payload.get("version") or 2) if isinstance(payload, dict) else 2,
            "dailyWordCount": daily_count,
            "cards": cards,
        }
        text = json.dumps(out, ensure_ascii=False, indent=2) + "\n"
        c = _store_file_resilient(
            c, share, LEARNING_PATH, text.encode("utf-8"), timeout=20, atomic=True, reconnect_fn=lambda: smb(cfg)
        )
        c = update_meta(cfg, learning_text=text, conn=c, persist_smb=True)
    finally:
        c.close()
    return {
        "message": f"已写入 \\\\{cfg['host']}\\{share}\\{LEARNING_PATH}（共 {len(cards)} 张，新生成语音 {generated_mp3} 条）",
        "generatedMp3": generated_mp3,
        "count": len(cards),
    }


def save_learning_image(cfg: dict, card_id: str, filename: str, b64_data: str) -> str:
    import base64
    raw = b64_data.split(",", 1)[-1].strip()
    img_bytes = base64.b64decode(raw)
    if len(img_bytes) > 2 * 1024 * 1024:
        raise SmbError("图片不能超过 2 MB")
    ext = pathlib.Path(filename or "pic.jpg").suffix.lower()
    if ext not in (".jpg", ".jpeg", ".png", ".webp"):
        ext = ".jpg"
    cid = re.sub(r"[^a-zA-Z0-9_\-]", "_", card_id or "word") or "word"
    rel_path = f"{LEARNING_IMAGE_DIR}/{cid}{ext}"
    share = cfg.get("playlistShare") or "data"
    c = smb(cfg)
    try:
        ensure_smb_dirs(c, share, LEARNING_IMAGE_DIR)
        c.storeFile(share, rel_path, io.BytesIO(img_bytes), timeout=20)
    finally:
        c.close()
    return rel_path


def nudge_tv(ip: str | None = None) -> bool:
    import urllib.request
    # 电视实机 IP 放最前：容器里的 127.0.0.1 指容器自己，192.168.31.200 是旧地址，都到不了电视
    ips = [ip] if ip else ["192.168.31.147", "127.0.0.1", "192.168.31.200"]
    for target_ip in ips:
        if not target_ip:
            continue
        try:
            req = urllib.request.Request(f"http://{target_ip}:8899/api/nudge", data=b"{}",
                                         headers={"Content-Type": "application/json"}, method="POST")
            with urllib.request.urlopen(req, timeout=1):
                return True
        except Exception:
            pass
    return False


def state_payload() -> dict:
    cfg = current_cfg()
    return {
        "ok": True,
        "settings": {
            "host": cfg.get("host", ""),
            "port": cfg.get("port", 445),
            "user": cfg.get("user", ""),
            "share": cfg.get("share", ""),
            "playlistShare": cfg.get("playlistShare", "data"),
            "playlistPath": cfg.get("playlistPath", "curated/tv.json"),
            "hasPassword": bool(cfg.get("password")),
            "configFile": str(CONFIG_FILE),
        },
        "lan": STATE["lan"],
    }


def lan_ips() -> list[str]:
    ips = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("223.5.5.5", 80))
        ips.add(s.getsockname()[0])
        s.close()
    except Exception:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127."):
                ips.add(ip)
    except Exception:
        pass
    return sorted(ips)


# --------------------------------------------------------------------------- 桌面版
# PC 桌面助手通过下列接口管理本地服务；网页控制台（CLI / Docker）不受影响。

def desktop_prefs() -> dict:
    prefs = {"lan": False, "port": 8765}
    try:
        if DESKTOP_FILE.exists():
            prefs.update(json.loads(DESKTOP_FILE.read_text(encoding="utf-8")))
    except Exception:
        pass
    return prefs


def save_desktop_prefs(patch: dict) -> dict:
    prefs = desktop_prefs()
    for k in ("lan", "port"):
        if k in patch:
            prefs[k] = bool(patch[k]) if k == "lan" else int(patch[k])
    try:
        DATA_DIR.mkdir(parents=True, exist_ok=True)
        DESKTOP_FILE.write_text(json.dumps(prefs, ensure_ascii=False, indent=2), encoding="utf-8")
    except Exception as e:
        raise SmbError(f"保存桌面偏好失败：{e}")
    return prefs


def desktop_urls() -> dict:
    port = int(STATE["port"])
    token = STATE["token"]
    k = urllib.parse.quote(token)
    ips = lan_ips()
    # 优先和 NAS 同一个网段，其次家用路由器网段；别把虚拟网卡地址当成手机访问地址
    nas = str(current_cfg().get("host") or "")
    prefix = ".".join(nas.split(".")[:3]) + "." if nas.count(".") == 3 else ""
    host = next((ip for ip in ips if prefix and ip.startswith(prefix)), None) \
        or next((ip for ip in ips if ip.startswith("192.168.")), None) \
        or (ips[0] if ips else "127.0.0.1")
    return {
        "local": f"http://127.0.0.1:{port}/?k={k}",
        "desktop": f"http://127.0.0.1:{port}/static/desktop.html?k={k}",
        "editor": f"http://127.0.0.1:{port}/static/index.html?k={k}",
        "phone": f"http://{host}:{port}/?k={k}",
        "host": host, "token": token, "port": port,
    }


def desktop_state() -> dict:
    cfg = current_cfg()
    hit = CACHE.get(("shares", cfg.get("host"), cfg.get("user")))
    return {
        "ok": True,
        "running": True,
        "frozen": FROZEN,
        "lan": bool(STATE["lan"]),
        "urls": desktop_urls(),
        "ips": lan_ips(),
        "dataDir": str(DATA_DIR),
        "configFile": str(CONFIG_FILE),
        "localTvFile": str(LOCAL_TV_FILE),
        "hasLocalTv": LOCAL_TV_FILE.exists(),
        "settings": {
            "host": cfg.get("host", ""), "port": cfg.get("port", 445),
            "user": cfg.get("user", ""), "share": cfg.get("share", ""),
            "playlistShare": cfg.get("playlistShare", "data"),
            "playlistPath": cfg.get("playlistPath", "curated/tv.json"),
            "hasPassword": bool(cfg.get("password")),
        },
        "connection": "ok" if hit else "unknown",
        "qrAvailable": _qr_available(),
        "prefs": desktop_prefs(),
        "canManage": DESKTOP["restart"] is not None and DESKTOP["quit"] is not None,
    }


def _qr_available() -> bool:
    try:
        import qrcode.image.svg  # noqa: F401
        return True
    except Exception:
        return False


def qr_svg(text: str) -> bytes:
    import qrcode
    import qrcode.image.svg
    img = qrcode.make(text, image_factory=qrcode.image.svg.SvgPathImage,
                      box_size=7, border=2)
    buf = io.BytesIO()
    img.save(buf)
    return buf.getvalue()


def desktop_check() -> dict:
    """首页「检测连接」：真连一次 SMB，顺便看清单是从哪读的。"""
    cfg = current_cfg()
    shares = list_shares(cfg)
    source, detail = "none", ""
    try:
        read_remote(cfg)
        source = "nas"
        detail = f"\\\\{cfg['host']}\\{cfg['playlistShare']}\\{cfg['playlistPath']}"
    except Exception as e:
        if LOCAL_TV_FILE.exists():
            source, detail = "local", str(LOCAL_TV_FILE)
        else:
            source, detail = "template", str(e)
    return {"ok": True, "connected": True, "shares": shares,
            "playlist": {"source": source, "detail": detail}}


# --------------------------------------------------------------------------- HTTP

def parse_range(header, total: int):
    """解析 HTTP Range 头（RFC 7233），只认单段 bytes 范围。

    返回三种结果之一：
      ("full", 0, total-1)  —— 没带 / 看不懂 / 多段 Range：按标准忽略，回 200 整个文件
      ("range", start, end) —— 合法范围（end 已被截到文件末尾，含端点）：回 206
      ("416", 0, 0)         —— 起点落在文件之外（或空文件）：回 416，不能假装成功
    """
    full = ("full", 0, max(total - 1, 0))
    if not header or not header.startswith("bytes="):
        return full
    spec = header[6:].strip()
    if "," in spec or "-" not in spec:
        return full
    first, _, last = spec.partition("-")
    first, last = first.strip(), last.strip()
    try:
        if first == "":
            # 后缀范围 bytes=-N：取最后 N 字节（旧实现把它当成 0-N，会多回开头的内容）
            if last == "":
                return full
            n = int(last)
            if n <= 0 or total <= 0:
                return ("416", 0, 0)
            return ("range", max(total - n, 0), total - 1)
        start = int(first)
        end = int(last) if last != "" else total - 1
    except ValueError:
        return full
    if start < 0 or (last != "" and end < start):
        return full                      # 语法非法：忽略 Range
    if total <= 0 or start >= total:
        return ("416", 0, 0)
    return ("range", start, min(end, total - 1))


def stream_error_status(exc: Exception) -> int:
    """把流媒体读取时的异常映射成合适的 HTTP 状态码。

    - 文件 / 共享不存在或无权访问（pysmb OperationFailure）→ 404。
      无权访问也回 404，是为了不向局域网里的陌生人暴露「这个路径存在」。
    - 连不上 NAS / 认证失败（SmbError）→ 502：问题在上游，不是电视的请求错了
    - 其他未预期的错误 → 500
    """
    try:
        from smb.smb_structs import OperationFailure
    except Exception:                    # pragma: no cover
        OperationFailure = ()
    if OperationFailure and isinstance(exc, OperationFailure):
        return 404
    if isinstance(exc, SmbError):
        return 502
    return 500


class Handler(BaseHTTPRequestHandler):
    server_version = "KidTvConsole/1.0"

    def log_message(self, fmt, *args):
        msg = fmt % args
        # /stream/ 也要留痕：运维要靠它判断电视到底走了 HTTP 206 还是 SMB 兜底
        if "/api/" in msg or "/stream/" in msg or msg.startswith("code "):
            say(f"  {msg}")

    # ---- helpers ----
    def json_out(self, obj, code: int = 200):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        try:
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            pass

    def html_out(self, body: bytes, ctype: str = "text/html; charset=utf-8"):
        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        try:
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            pass

    def _stream_fail(self, code: int, extra: dict | None = None):
        """流媒体错误：只回状态行 + Content-Length: 0，HEAD 和 GET 通用。"""
        self.send_response(code)
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def handle_stream(self, share: str, target: str, head: bool = False):
        headers_sent = False
        c = None
        try:
            cfg = current_cfg()
            c = smb(cfg)
            target = norm(target)          # 同时丢掉 .. 段，路径穿越不出共享根
            attrs = c.getAttributes(share, target)
            total = int(getattr(attrs, "file_size", 0) or 0)
            name = target.rsplit("/", 1)[-1]
            ctype = mimetypes.guess_type(name)[0] or "video/mp4"

            kind, start, end = parse_range(self.headers.get("Range"), total)
            if kind == "416":
                # 起点超出文件末尾：必须 416 + Content-Range: bytes */total，让播放器知道真实大小
                return self._stream_fail(416, {"Content-Range": f"bytes */{total}"})

            if kind == "range":
                length = end - start + 1
                self.send_response(206)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Range", f"bytes {start}-{end}/{total}")
                self.send_header("Content-Length", str(length))
            else:
                length = total
                self.send_response(200)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Length", str(total))
            self.send_header("Accept-Ranges", "bytes")
            self.end_headers()
            headers_sent = True

            if head or length <= 0:
                return                      # HEAD 只要头，不拉文件内容
            if kind == "range":
                c.retrieveFileFromOffset(share, target, self.wfile, offset=start,
                                         max_length=length, timeout=60)
            else:
                c.retrieveFile(share, target, self.wfile, timeout=60)
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            pass
        except Exception as e:
            code = stream_error_status(e)
            say(f"流媒体读取失败（{code}）：{e}")
            # 响应头已经发出去了就不能再换状态码，直接断开连接让客户端重试
            if headers_sent:
                self.close_connection = True
            else:
                try:
                    self._stream_fail(code)
                except Exception:
                    pass
        finally:
            if c is not None:
                try:
                    c.close()
                except Exception:
                    pass

    def do_HEAD(self):
        """部分播放器 / 代理会先发 HEAD 探测大小与是否支持 Range；只服务 /stream/。"""
        path = urllib.parse.urlparse(self.path).path
        if path.startswith("/stream/"):
            parts = path[len("/stream/"):].split("/", 1)
            if len(parts) == 2:
                return self.handle_stream(urllib.parse.unquote(parts[0]),
                                          urllib.parse.unquote(parts[1]), head=True)
            return self._stream_fail(400)
        return self._stream_fail(404)

    def query(self) -> dict:
        return urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)

    def authorized(self) -> bool:
        k = self.headers.get("X-Console-Token") or self.query().get("k", [""])[0]
        if not k:
            # 没带访问码 = 正常的「首次打开显示登录门」，不计失败；
            # 否则登录页一次并发几个 API 就会把自己锁 5 分钟。
            return False
        ok = secrets.compare_digest(str(k), STATE["token"])
        key = client_key(self)
        if ok:
            AUTH_FAILS.pop(key, None)
        else:
            auth_failed(key)
        return ok

    def deny_locked(self) -> bool:
        if not auth_blocked(client_key(self)):
            return False
        self.json_out({"ok": False,
                       "error": "访问码连续输错，已临时锁定 5 分钟，请稍后再试"}, 429)
        return True

    def body(self) -> dict:
        n = int(self.headers.get("Content-Length", 0) or 0)
        if not n:
            return {}
        try:
            return json.loads(self.rfile.read(n).decode("utf-8"))
        except Exception as e:
            raise SmbError(f"请求体不是合法 JSON：{e}")

    @staticmethod
    def one(q: dict, key: str, default: str = "") -> str:
        return q.get(key, [default])[0]

    # ---- routes ----
    def do_GET(self):
        path = urllib.parse.urlparse(self.path).path
        try:
            # 无需访问码：桌面启动器用它判断「是不是已经有一个助手在跑」
            if path == "/api/desktop/ping":
                return self.json_out({"ok": True, "app": "kidtv-console",
                                      "port": int(STATE["port"]),
                                      "lan": bool(STATE["lan"])})
            # 电视端按需拉取预检清单（仅非敏感版本号/SHA-256，不漏账号/PIN/路径，热路径走内存 0 磁盘 I/O）
            if path == "/api/meta":
                return self.json_out(get_meta_manifest(current_cfg()))
            if path == "/desktop":
                f = STATIC / "desktop.html"
                return self.html_out(f.read_bytes() if f.exists()
                                     else b"<h1>missing desktop.html</h1>")
            if path in ("/", "/index.html", "/static/index.html"):
                f = STATIC / "index.html"
                if not f.exists():
                    return self.html_out("<h1>缺少 tools/static/index.html</h1>".encode("utf-8"))
                return self.html_out(f.read_bytes())
            if path.startswith("/static/"):
                f = (STATIC / path[len("/static/"):]).resolve()
                if STATIC not in f.parents and f != STATIC:
                    return self.json_out({"ok": False, "error": "非法路径"}, 403)
                if f.exists() and f.is_file():
                    ctype = mimetypes.guess_type(str(f))[0] or "application/octet-stream"
                    if ctype.startswith("text/") or "javascript" in ctype:
                        ctype += "; charset=utf-8"
                    return self.html_out(f.read_bytes(), ctype)
                return self.json_out({"ok": False, "error": "找不到文件"}, 404)
            if path == "/favicon.ico":
                self.send_response(204)
                self.end_headers()
                return
            if path.startswith("/stream/"):
                parts = path[len("/stream/"):].split("/", 1)
                if len(parts) == 2:
                    # 共享名也可能含中文 / 空格，电视端用 Uri.encode(share) 编码过，这里必须一起解码
                    return self.handle_stream(urllib.parse.unquote(parts[0]), urllib.parse.unquote(parts[1]))
                return self.json_out({"ok": False, "error": "流媒体路径不完整"}, 400)
            if not path.startswith("/api/"):
                return self.json_out({"ok": False, "error": "未知路径"}, 404)
            if self.deny_locked():
                return
            if not self.authorized():
                return self.json_out({"ok": False, "error": "访问码不对，请用启动时的完整链接打开"}, 401)

            cfg = current_cfg()
            q = self.query()

            if path == "/api/desktop/state":
                return self.json_out(desktop_state())
            if path == "/api/desktop/logs":
                return self.json_out({"ok": True, "lines": list(LOG_LINES)[-120:]})
            if path == "/api/desktop/qr":
                text = self.one(q, "text")
                if not text:
                    raise SmbError("二维码内容为空")
                return self.html_out(qr_svg(text), "image/svg+xml; charset=utf-8")
            if path == "/api/state":
                out = state_payload()
                try:
                    out["shares"] = list_shares(cfg)
                except Exception as e:
                    out["shares"] = []
                    out["warning"] = str(e)
                return self.json_out(out)

            if path == "/api/shares":
                return self.json_out({"ok": True, "shares": list_shares(cfg)})

            if path == "/api/config":
                try:
                    text = read_remote(cfg)
                    return self.json_out({
                        "ok": True, "data": json.loads(text), "source": "nas",
                        "baseHash": text_sha256(text),
                        "where": f"\\\\{cfg['host']}\\{cfg['playlistShare']}\\{cfg['playlistPath']}",
                    })
                except Exception as e:
                    if LOCAL_TV_FILE.exists():
                        try:
                            data = json.loads(LOCAL_TV_FILE.read_text(encoding="utf-8-sig"))
                            return self.json_out({"ok": True, "data": data, "source": "local",
                                                  "baseHash": "",
                                                  "warning": f"NAS 读取失败（{e}），已改用本地 tv.json"})
                        except Exception:
                            pass
                    return self.json_out({
                        "ok": True, "data": load_template(), "source": "template",
                        "baseHash": "",
                        "warning": f"NAS 上还没有清单（{e}），已载入公开模板，改完点「保存到 NAS」即可",
                    })

            if path == "/api/sync-status":
                return self.json_out(read_sync_status(cfg))

            if path == "/api/control":
                return self.json_out(read_control(cfg))

            if path == "/api/template":
                return self.json_out({"ok": True, "data": load_template(), "source": "template"})

            if path == "/api/browse":
                share = self.one(q, "share") or cfg["share"]
                if not share:
                    raise SmbError("先在「连接设置」里填视频共享名，或在上方选一个共享")
                return self.json_out(browse(cfg, share, self.one(q, "path")))

            if path == "/api/count":
                share = self.one(q, "share") or cfg["share"]
                target = self.one(q, "path")
                n = cached(("count", cfg["host"], share, target),
                           lambda: count_videos(cfg, share, target))
                return self.json_out({"ok": True, "path": target, "videos": n})

            if path == "/api/scan":
                share = self.one(q, "share") or cfg["share"]
                return self.json_out(scan(cfg, share, self.one(q, "path")))

            if path == "/api/episodes":
                folder = self.one(q, "folder")
                share = self.one(q, "share") or cfg.get("share", "")
                episodes = cached(("episodes", cfg["host"], share, folder),
                                  lambda: list_episodes(cfg, share, folder))
                return self.json_out({"ok": True, "episodes": episodes})

            if path == "/api/learning":
                return self.json_out(read_learning_data(cfg))

            if path == "/api/learning-report":
                return self.json_out(read_learning_report(cfg))

            if path == "/api/download":
                share = self.one(q, "share") or cfg["share"]
                target = norm(self.one(q, "path"))
                name = target.rsplit("/", 1)[-1]
                size = int(self.one(q, "size", "0") or 0)
                c = smb(cfg)
                try:
                    self.send_response(200)
                    self.send_header("Content-Type", mimetypes.guess_type(name)[0]
                                     or "application/octet-stream")
                    if size:
                        self.send_header("Content-Length", str(size))
                    self.send_header("Content-Disposition",
                                     "attachment; filename*=UTF-8''" + urllib.parse.quote(name))
                    self.end_headers()
                    c.retrieveFile(share, target, self.wfile, timeout=120)
                except (BrokenPipeError, ConnectionResetError):
                    pass
                except Exception as e:
                    # 响应头已发出，不能再回 JSON；直接断连让浏览器提示下载失败
                    say(f"  下载失败：{e}")
                    self.close_connection = True
                finally:
                    c.close()
                return

            return self.json_out({"ok": False, "error": "未知 API"}, 404)
        except ConflictError as e:
            return self.json_out({
                "ok": False, "conflict": True,
                "currentHash": e.current_hash, "expectedHash": e.expected_hash,
                "error": str(e),
            }, 409)
        except SmbError as e:
            return self.json_out({"ok": False, "error": str(e)}, 400)
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            return
        except Exception as e:
            say(traceback.format_exc())
            return self.json_out({"ok": False, "error": str(e)}, 500)

    def do_POST(self):
        path = urllib.parse.urlparse(self.path).path
        try:
            if self.deny_locked():
                return
            if not self.authorized():
                return self.json_out({"ok": False, "error": "访问码不对，请用启动时的完整链接打开"}, 401)
            data = self.body()

            if path == "/api/desktop/check":
                return self.json_out(desktop_check())
            if path == "/api/desktop/prefs":
                return self.json_out({"ok": True, "prefs": save_desktop_prefs(data)})
            if path == "/api/desktop/lan":
                enabled = bool(data.get("enabled"))
                cb = DESKTOP["restart"]
                if not cb:
                    raise SmbError("当前是命令行 / Docker 模式，请用桌面版启动才能一键切换")
                save_desktop_prefs({"lan": enabled})
                threading.Timer(0.4, _safe, args=(cb, enabled)).start()
                return self.json_out({"ok": True,
                                      "message": ("已开启" if enabled else "已关闭") +
                                                 "手机访问，正在重新绑定服务…"})
            if path == "/api/desktop/quit":
                if self.client_address[0] not in ("127.0.0.1", "::1"):
                    return self.json_out({"ok": False, "error": "只允许在电脑本机退出"}, 403)
                cb = DESKTOP["quit"]
                if not cb:
                    raise SmbError("当前是命令行 / Docker 模式，请关掉终端窗口退出")
                threading.Timer(0.4, _safe, args=(cb,)).start()
                return self.json_out({"ok": True, "message": "正在退出"})

            if path == "/api/settings":
                cfg = current_cfg()
                for k in ("host", "port", "user", "share", "playlistShare", "playlistPath"):
                    if k in data and str(data[k]).strip():
                        cfg[k] = str(data[k]).strip()
                if data.get("password"):       # 留空 = 沿用已保存的密码
                    cfg["password"] = str(data["password"])
                cfg["port"] = int(cfg.get("port") or 445)
                shares = list_shares(cfg)      # 顺带验证账号可用
                if data.get("save", True):
                    save_cfg(cfg)
                with LOCK:
                    STATE["cfg"] = cfg
                CACHE.clear()
                invalidate_meta_cache()
                return self.json_out({"ok": True, "shares": shares,
                                      "message": f"已连接 {cfg['host']}，找到 {len(shares)} 个共享"})

            if path == "/api/browse" or path == "/api/scan":
                cfg = current_cfg()
                share = data.get("share") or cfg["share"]
                if path.endswith("scan"):
                    return self.json_out(scan(cfg, share, data.get("path", "")))
                return self.json_out(browse(cfg, share, data.get("path", "")))

            if path == "/api/control":
                return self.json_out(write_control(current_cfg(), data))

            if path == "/api/config":
                payload = data.get("data")
                if not isinstance(payload, dict) or "sections" not in payload:
                    raise SmbError("清单格式不对：必须是含 sections 的 JSON 对象")
                validate_pin_fields(payload)
                # 电视靠 tv.json 里的 nas 段连 SMB。控制台知道真实密码（前端不回显），
                # 保存时自动同步成当前连接设置，避免用户载入模板后忘改占位符账号。
                cfg = current_cfg()
                if data.get("syncNas", True) and cfg.get("password"):
                    payload["nas"] = {
                        "host": cfg["host"],
                        "port": int(cfg.get("port") or 445),
                        "user": cfg["user"],
                        "password": cfg["password"],
                        "share": cfg["share"],
                    }
                    payload["playlistShare"] = cfg.get("playlistShare") or "data"
                cfg_ver = make_config_version()
                payload["configVersion"] = cfg_ver
                text = json.dumps(payload, ensure_ascii=False, indent=2) + "\n"
                target = data.get("target", "nas")
                new_hash = text_sha256(text)
                if target == "local":
                    LOCAL_TV_FILE.write_text(text, encoding="utf-8")
                    msg = f"已写入本地 {LOCAL_TV_FILE}（{len(text.encode('utf-8'))} 字节）"
                else:
                    msg, new_hash = write_remote(
                        current_cfg(),
                        text,
                        expected_base_hash=str(data.get("baseHash") or ""),
                        force=bool(data.get("force")),
                    )
                threading.Thread(target=nudge_tv, daemon=True).start()
                return self.json_out({"ok": True, "message": msg,
                                      "newHash": new_hash,
                                      "configVersion": cfg_ver,
                                      "bytes": len(text.encode("utf-8"))})

            if path == "/api/learning":
                info = save_learning_data(current_cfg(), data.get("data", data))
                threading.Thread(target=nudge_tv, daemon=True).start()
                return self.json_out({"ok": True, **info})

            if path == "/api/learning/image":
                rel_img = save_learning_image(
                    current_cfg(),
                    data.get("id", "word"),
                    data.get("filename", "pic.jpg"),
                    data.get("dataBase64", ""),
                )
                return self.json_out({"ok": True, "path": rel_img})

            if path == "/api/covers/resolve":
                cfg = current_cfg()
                items = data.get("items")
                if not isinstance(items, list):
                    raise SmbError("缺少 items 数组")
                v_share = str(data.get("videoShare") or cfg.get("share") or "")
                c_share = str(data.get("coverShare") or cfg.get("playlistShare") or "data")
                c = smb(cfg)
                try:
                    results = cover_gen.resolve_existing_covers(
                        c, cfg, items, video_share=v_share, cover_share=c_share
                    )
                finally:
                    c.close()
                return self.json_out({"ok": True, "results": results})

            if path == "/api/covers/generate":
                cfg = current_cfg()
                items = data.get("items")
                auto_folder = str(data.get("autoFolder") or "").strip().strip("/")
                if not isinstance(items, list):
                    items = []
                if not items and not auto_folder:
                    raise SmbError("缺少 items 数组或 autoFolder 目录")
                v_share = str(data.get("videoShare") or cfg.get("share") or "")
                c_share = str(data.get("coverShare") or cfg.get("playlistShare") or "data")
                port = self.server.server_port if getattr(self, "server", None) else STATE.get("port", 8765)
                stream_base = f"http://127.0.0.1:{port}"
                c = smb(cfg)
                try:
                    if not items and auto_folder:
                        def _collect_videos(cur_rel: str, depth: int = 0) -> list[dict]:
                            if depth > 3:
                                return []
                            out_v: list[dict] = []
                            try:
                                entries = c.listPath(v_share, norm(cur_rel), timeout=20)
                            except Exception:
                                return []
                            entries = [e for e in entries if e.filename not in (".", "..")
                                       and not e.filename.startswith(".") and e.filename != "@tmp"]
                            entries.sort(key=lambda e: natural_key(e.filename))
                            for e in entries:
                                sub = rel(norm(cur_rel) + "/" + e.filename)
                                if e.isDirectory:
                                    out_v.extend(_collect_videos(sub, depth + 1))
                                elif is_video(e.filename):
                                    out_v.append({"title": clean_title(e.filename.rsplit(".", 1)[0]), "file": sub})
                            return out_v
                        items = _collect_videos(auto_folder)
                        if not items:
                            raise SmbError(f"自动轮换目录 {auto_folder} 里没有找到视频文件")
                    res = cover_gen.generate_missing_covers(
                        c, cfg, items,
                        stream_base_url=stream_base,
                        video_share=v_share,
                        cover_share=c_share,
                        force=bool(data.get("force")),
                    )
                    if auto_folder:
                        res["autoFolder"] = auto_folder
                finally:
                    c.close()
                return self.json_out(res)

            if path == "/api/nudge":
                tv_ip = data.get("ip") or self.one(self.query(), "ip")
                nudged = nudge_tv(tv_ip)
                return self.json_out({"ok": True, "nudged": nudged})

            return self.json_out({"ok": False, "error": "未知 API"}, 404)
        except ConflictError as e:
            return self.json_out({
                "ok": False, "conflict": True,
                "currentHash": e.current_hash, "expectedHash": e.expected_hash,
                "error": str(e),
            }, 409)
        except SmbError as e:
            return self.json_out({"ok": False, "error": str(e)}, 400)
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            return
        except Exception as e:
            say(traceback.format_exc())
            return self.json_out({"ok": False, "error": str(e)}, 500)


def get_token(arg_token: str | None) -> str:
    if arg_token:
        return arg_token
    if os.environ.get("KIDTV_TOKEN"):
        return os.environ["KIDTV_TOKEN"]
    try:
        if TOKEN_FILE.exists():
            t = TOKEN_FILE.read_text(encoding="utf-8").strip()
            if t:
                return t
        # 16 位十六进制：够强，又能手输 / 复制（旧的 8 位访问码继续沿用，不破坏书签）
        t = secrets.token_hex(8)
        TOKEN_FILE.write_text(t, encoding="utf-8")
        return t
    except Exception:
        return secrets.token_hex(8)


def _safe(cb, *args) -> None:
    try:
        cb(*args)
    except Exception as e:
        say(f"桌面操作失败：{e}")


def init_state(config: str | None = None, token: str | None = None,
               lan: bool = False, port: int = 8765) -> str:
    """命令行和 PC 桌面启动器共用；返回访问码。"""
    global CONFIG_FILE, TOKEN_FILE, DESKTOP_FILE
    if config:
        CONFIG_FILE = pathlib.Path(config)
        TOKEN_FILE = CONFIG_FILE.parent / ".console_token"
        DESKTOP_FILE = CONFIG_FILE.parent / ".console_desktop.json"
    STATE["cfg"] = load_cfg()
    STATE["token"] = get_token(token)
    STATE["lan"] = bool(lan)
    STATE["port"] = int(port)
    return STATE["token"]


def make_server(bind: str, port: int) -> ThreadingHTTPServer:
    srv = ThreadingHTTPServer((bind, int(port)), Handler)
    srv.daemon_threads = True
    return srv


def print_banner(lan: bool, port: int) -> str:
    u = desktop_urls()
    say("\n小剧场 · 片单控制台")
    say("=" * 56)
    say(f"  配置文件 : {CONFIG_FILE}")
    say(f"  NAS      : {STATE['cfg']['host'] or '（未配置，进页面点连接设置）'}")
    say(f"  访问码   : {STATE['token']}  （API 必须携带，链接里已带 k=）")
    say(f"  本机打开 : {u['local']}")
    if lan:
        for ip in lan_ips():
            say(f"  手机打开 : http://{ip}:{port}/?k={STATE['token']}")
        say("  手机需和这台机器在同一个 WiFi / 局域网")
        if len(STATE["token"]) < 12:
            say("  ! 当前访问码偏短；要放到外网，请先用 --token / KIDTV_TOKEN 换成 16 位以上强码")
    else:
        say("  想让手机也能打开：加 --lan 重新启动")
    say("=" * 56)
    try:
        import qrcode  # 可选：终端打印二维码，手机扫一下就进
        qr = qrcode.QRCode(border=1)
        qr.add_data(u["phone"])
        qr.make()
        qr.print_ascii(invert=True)
    except Exception:
        pass
    say("Ctrl+C 停止\n")
    return u["local"]


def main():
    ap = argparse.ArgumentParser(description="小剧场片单控制台")
    ap.add_argument("--lan", action="store_true", help="监听 0.0.0.0，允许手机等局域网设备访问")
    ap.add_argument("--port", type=int, default=int(os.environ.get("KIDTV_PORT", "8765")))
    ap.add_argument("--token", help="自定义访问码（默认自动生成并记在 .console_token）")
    ap.add_argument("--config", help="指定 nas.local.json 路径")
    ap.add_argument("--no-browser", action="store_true", help="不自动打开浏览器")
    args = ap.parse_args()

    init_state(args.config, args.token, args.lan, args.port)
    url_local = print_banner(args.lan, args.port)
    server = make_server("0.0.0.0" if args.lan else "127.0.0.1", args.port)
    if not args.no_browser:
        try:
            webbrowser.open(url_local)
        except Exception:
            pass
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        say("\n已停止")
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
