#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""小剧场 · 家庭公告板与待办独立公网服务（RQ-009）。

零第三方依赖，直接运行或通过 Docker 部署到公网 VPS：
    FAMILY_BOARD_TOKEN=你的24位强口令 python server.py
"""
from __future__ import annotations

import hmac
import json
import os
import pathlib
import secrets
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any
from urllib.parse import parse_qs, urlparse

from db import FamilyBoardDB, parse_quick_text

BASE_DIR = pathlib.Path(__file__).resolve().parent
STATIC_INDEX = BASE_DIR / "static" / "index.html"

AUTH_MAX_FAILS = 5
AUTH_LOCK_SEC = 300
MAX_BODY_BYTES = 128 * 1024


class RateLimiter:
    """按客户端 IP 限制连续鉴权失败次数（防公网暴力猜码）。"""

    def __init__(self, max_fails: int = AUTH_MAX_FAILS, lock_sec: int = AUTH_LOCK_SEC):
        self._max_fails = max_fails
        self._lock_sec = lock_sec
        self._lock = threading.Lock()
        self._fails: dict[str, list[Any]] = {}

    def is_blocked(self, key: str, now_s: float | None = None) -> bool:
        t = time.time() if now_s is None else now_s
        with self._lock:
            rec = self._fails.get(key)
            if not rec:
                return False
            if rec[1] > t:
                return True
            if rec[1]:
                self._fails.pop(key, None)
            return False

    def record_failure(self, key: str, now_s: float | None = None) -> None:
        t = time.time() if now_s is None else now_s
        with self._lock:
            rec = self._fails.setdefault(key, [0, 0.0])
            rec[0] += 1
            if rec[0] >= self._max_fails:
                rec[1] = t + self._lock_sec

    def clear(self, key: str) -> None:
        with self._lock:
            self._fails.pop(key, None)


class FamilyBoardServer(ThreadingHTTPServer):
    allow_reuse_address = True

    def __init__(
        self,
        addr: tuple[str, int],
        db: FamilyBoardDB,
        token: str,
        trust_proxy: bool = False,
        wecom_token: str = "",
    ):
        self.db = db
        self.token = token
        self.trust_proxy = trust_proxy
        self.wecom_token = wecom_token
        self.limiter = RateLimiter()
        super().__init__(addr, FamilyBoardHandler)


class FamilyBoardHandler(BaseHTTPRequestHandler):
    server: FamilyBoardServer

    def log_message(self, fmt: str, *args: Any) -> None:
        # 不打印任何 Token 或敏感头，仅记录方法与路径
        sys.stdout.write(f"[family-board] {self.client_key()} {fmt % args}\n")
        sys.stdout.flush()

    def client_key(self) -> str:
        if self.server.trust_proxy:
            xff = self.headers.get("X-Forwarded-For", "")
            if xff:
                return xff.split(",")[0].strip()
        return self.client_address[0]

    def _send_cors_headers(self) -> None:
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "Content-Type, Authorization, X-Token")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, PATCH, DELETE, OPTIONS")

    def do_OPTIONS(self) -> None:
        self.send_response(204)
        self._send_cors_headers()
        self.send_header("Content-Length", "0")
        self.end_headers()

    def _send_json(self, code: int, obj: Any, extra_headers: dict[str, str] | None = None) -> None:
        raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self._send_cors_headers()
        if extra_headers:
            for k, v in extra_headers.items():
                self.send_header(k, v)
        self.end_headers()
        self.wfile.write(raw)

    def _send_html(self, html_bytes: bytes) -> None:
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(html_bytes)))
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        self.wfile.write(html_bytes)

    def _read_json_body(self) -> dict[str, Any]:
        length = int(self.headers.get("Content-Length") or "0")
        if length < 0 or length > MAX_BODY_BYTES:
            raise ValueError("请求体过大")
        raw = self.rfile.read(length) if length > 0 else b"{}"
        if not raw.strip():
            return {}
        data = json.loads(raw.decode("utf-8"))
        if not isinstance(data, dict):
            raise ValueError("JSON 必须为对象")
        return data

    def _extract_token(self, qs: dict[str, list[str]]) -> str:
        auth = self.headers.get("Authorization", "").strip()
        if auth.lower().startswith("bearer "):
            return auth[7:].strip()
        xt = self.headers.get("X-Token", "").strip()
        if xt:
            return xt
        q_tok = qs.get("token", [])
        if q_tok:
            return q_tok[0].strip()
        return ""

    def _check_auth(
        self,
        qs: dict[str, list[str]],
        allowed_roles: tuple[str, ...] | None = None,
    ) -> dict[str, Any] | None:
        key = self.client_key()
        if self.server.limiter.is_blocked(key):
            self._send_json(429, {"ok": False, "error": "鉴权失败次数过多，请 5 分钟后再试"})
            return None
        supplied = self._extract_token(qs)
        principal: dict[str, Any] | None = None
        if supplied:
            if self.server.token and hmac.compare_digest(supplied, self.server.token):
                principal = {"id": "env_admin", "label": "管理员", "role": "admin"}
            else:
                principal = self.server.db.resolve_token(supplied)
        if principal is None:
            self.server.limiter.record_failure(key)
            self._send_json(401, {"ok": False, "error": "访问码无效或已失效"})
            return None
        self.server.limiter.clear(key)
        if allowed_roles and principal["role"] not in allowed_roles:
            self._send_json(403, {"ok": False, "error": "当前设备权限不足"})
            return None
        return principal

    # ---------------- GET ----------------

    def do_GET(self) -> None:
        parsed = urlparse(self.path)
        path = parsed.path.rstrip("/") or "/"
        qs = parse_qs(parsed.query)

        if path == "/healthz":
            self._send_json(200, {"ok": True, "service": "kidtv-family-board"})
            return

        if path == "/":
            if not STATIC_INDEX.exists():
                self._send_json(404, {"ok": False, "error": "index.html missing"})
                return
            self._send_html(STATIC_INDEX.read_bytes())
            return

        if path == "/api/wecom/callback":
            if not self.server.wecom_token:
                self._send_json(501, {"ok": False, "error": "企业微信回调尚未配置（预留接口）"})
                return
            self._send_json(200, {"ok": True, "message": "wecom callback placeholder"})
            return

        if path == "/api/auth/status":
            self._send_json(
                200,
                {
                    "ok": True,
                    "initialized": self.server.db.is_initialized(),
                    "envTokenConfigured": bool(self.server.token),
                },
            )
            return

        if path == "/api/auth/me":
            principal = self._check_auth(qs)
            if not principal:
                return
            self._send_json(200, {"ok": True, **principal})
            return

        if path == "/api/admin/devices":
            principal = self._check_auth(qs, allowed_roles=("admin",))
            if not principal:
                return
            self._send_json(200, {"ok": True, "devices": self.server.db.list_devices()})
            return

        if path == "/api/board":
            principal = self._check_auth(qs)
            if not principal:
                return
            include_exp = qs.get("all", ["0"])[0] in ("1", "true", "yes")
            payload, etag = self.server.db.get_board(include_expired=include_exp)
            inm = (self.headers.get("If-None-Match") or "").strip()
            if inm and inm == etag:
                self.send_response(304)
                self.send_header("ETag", etag)
                self.end_headers()
                return
            self._send_json(200, {"ok": True, **payload}, extra_headers={"ETag": etag})
            return

        self._send_json(404, {"ok": False, "error": "not found"})

    # ---------------- POST ----------------

    def do_POST(self) -> None:
        parsed = urlparse(self.path)
        path = parsed.path.rstrip("/")
        qs = parse_qs(parsed.query)

        if path == "/api/wecom/callback":
            if not self.server.wecom_token:
                self._send_json(501, {"ok": False, "error": "企业微信回调尚未配置（预留接口）"})
                return
            self._send_json(200, {"ok": True})
            return

        if path in ("/api/auth/setup", "/api/auth/login", "/api/auth/claim"):
            key = self.client_key()
            if self.server.limiter.is_blocked(key):
                self._send_json(429, {"ok": False, "error": "尝试次数过多，请 5 分钟后再试"})
                return
            try:
                body = self._read_json_body()
            except Exception as e:
                self._send_json(400, {"ok": False, "error": f"无效请求体：{e}"})
                return

            if path == "/api/auth/setup":
                try:
                    issued = self.server.db.setup_admin(
                        passcode=str(body.get("passcode", "")),
                        label=str(body.get("label", "家长管理员")),
                    )
                    self.server.limiter.clear(key)
                    self._send_json(201, {"ok": True, **issued})
                except PermissionError as e:
                    self._send_json(403, {"ok": False, "error": str(e)})
                except ValueError as e:
                    self._send_json(400, {"ok": False, "error": str(e)})
                return

            if path == "/api/auth/login":
                pw = str(body.get("passcode", "")).strip()
                label = str(body.get("label", "家长手机")).strip() or "家长手机"
                ok_env = bool(self.server.token) and bool(pw) and hmac.compare_digest(pw, self.server.token)
                ok_db = self.server.db.verify_admin_passcode(pw)
                if not (ok_env or ok_db):
                    self.server.limiter.record_failure(key)
                    self._send_json(401, {"ok": False, "error": "口令不正确"})
                    return
                self.server.limiter.clear(key)
                issued = self.server.db.issue_device_token(label=label, role="admin")
                self._send_json(200, {"ok": True, **issued})
                return

            if path == "/api/auth/claim":
                code = str(body.get("code", "")).strip()
                claimed = self.server.db.claim_invite(code)
                if claimed is None:
                    self.server.limiter.record_failure(key)
                    self._send_json(401, {"ok": False, "error": "邀请码或配对码无效、已使用或已过期"})
                    return
                self.server.limiter.clear(key)
                self._send_json(200, {"ok": True, **claimed})
                return

        principal = self._check_auth(qs)
        if not principal:
            return

        try:
            body = self._read_json_body()
        except Exception as e:
            self._send_json(400, {"ok": False, "error": f"无效请求体：{e}"})
            return

        default_author = "" if principal["role"] == "tv" else str(principal.get("label", ""))

        try:
            if path == "/api/auth/logout":
                did = str(principal.get("id", ""))
                if did and did != "env_admin":
                    self.server.db.revoke_device(did)
                self._send_json(200, {"ok": True})
                return

            if path == "/api/admin/invites":
                if principal["role"] != "admin":
                    self._send_json(403, {"ok": False, "error": "仅管理员可生成邀请或配对码"})
                    return
                inv = self.server.db.create_invite(
                    kind=str(body.get("kind", "link")),
                    label=str(body.get("label", "")),
                    ttl_minutes=body.get("ttlMinutes"),
                )
                self._send_json(201, {"ok": True, "invite": inv})
                return

            if path.startswith("/api/admin/devices/") and path.endswith("/revoke"):
                if principal["role"] != "admin":
                    self._send_json(403, {"ok": False, "error": "仅管理员可吊销设备"})
                    return
                did = path[len("/api/admin/devices/") : -len("/revoke")].strip("/")
                if self.server.db.revoke_device(did):
                    self._send_json(200, {"ok": True})
                else:
                    self._send_json(404, {"ok": False, "error": "设备不存在或已吊销"})
                return

            if path == "/api/admin/passcode":
                if principal["role"] != "admin":
                    self._send_json(403, {"ok": False, "error": "仅管理员可修改口令"})
                    return
                ok = self.server.db.change_admin_passcode(
                    current_passcode=str(body.get("currentPasscode", "")),
                    new_passcode=str(body.get("newPasscode", "")),
                )
                if not ok:
                    self._send_json(401, {"ok": False, "error": "原管理员口令不正确"})
                    return
                self._send_json(200, {"ok": True})
                return

            if path == "/api/notices":
                if principal["role"] == "tv":
                    self._send_json(403, {"ok": False, "error": "电视设备仅支持查看与勾选待办"})
                    return
                author = str(body.get("author", "")).strip() or default_author
                item = self.server.db.add_notice(
                    content=str(body.get("content", "")),
                    author=author,
                    pinned=bool(body.get("pinned", False)),
                    expiry_preset=str(body.get("expiry", "forever")),
                    expire_at_ms=body.get("expireAtMs"),
                )
                self._send_json(201, {"ok": True, "notice": item})
                return

            if path == "/api/todos":
                if principal["role"] == "tv":
                    self._send_json(403, {"ok": False, "error": "电视设备仅支持查看与勾选待办"})
                    return
                author = str(body.get("author", "")).strip() or default_author
                item = self.server.db.add_todo(
                    title=str(body.get("title", "")),
                    author=author,
                )
                self._send_json(201, {"ok": True, "todo": item})
                return

            if path == "/api/todos/clear-done":
                if principal["role"] == "tv":
                    self._send_json(403, {"ok": False, "error": "电视设备仅支持查看与勾选待办"})
                    return
                removed = self.server.db.clear_done_todos()
                self._send_json(200, {"ok": True, "removed": removed})
                return

            if path.startswith("/api/todos/") and path.endswith("/toggle"):
                tid = path[len("/api/todos/") : -len("/toggle")].strip("/")
                explicit_done = body.get("done") if "done" in body else None
                updated = self.server.db.toggle_todo(tid, done=explicit_done)
                if updated is None:
                    self._send_json(404, {"ok": False, "error": "待办不存在"})
                    return
                self._send_json(200, {"ok": True, "todo": updated})
                return

            if path == "/api/quick":
                if principal["role"] == "tv":
                    self._send_json(403, {"ok": False, "error": "电视设备仅支持查看与勾选待办"})
                    return
                text = str(body.get("text", ""))
                author = str(body.get("author", "")).strip() or default_author
                default_kind = str(body.get("kind", "notice"))
                default_pinned = bool(body.get("pinned", False))
                expiry = str(body.get("expiry", "forever"))
                kind, content, pinned = parse_quick_text(text, default_kind, default_pinned)
                if not content:
                    self._send_json(400, {"ok": False, "error": "内容不能为空"})
                    return
                if kind == "todo":
                    todo = self.server.db.add_todo(title=content, author=author)
                    self._send_json(201, {"ok": True, "kind": "todo", "todo": todo})
                else:
                    notice = self.server.db.add_notice(
                        content=content, author=author, pinned=pinned, expiry_preset=expiry
                    )
                    self._send_json(201, {"ok": True, "kind": "notice", "notice": notice})
                return
        except ValueError as e:
            self._send_json(400, {"ok": False, "error": str(e)})
            return

        self._send_json(404, {"ok": False, "error": "not found"})

    # ---------------- PATCH ----------------

    def do_PATCH(self) -> None:
        parsed = urlparse(self.path)
        path = parsed.path.rstrip("/")
        qs = parse_qs(parsed.query)
        if not self._check_auth(qs, allowed_roles=("admin", "member")):
            return
        try:
            body = self._read_json_body()
        except Exception as e:
            self._send_json(400, {"ok": False, "error": f"无效请求体：{e}"})
            return

        if path.startswith("/api/notices/"):
            nid = path[len("/api/notices/") :].strip("/")
            updated = self.server.db.update_notice(
                nid,
                content=body.get("content"),
                author=body.get("author"),
                pinned=body.get("pinned") if "pinned" in body else None,
                expiry_preset=body.get("expiry"),
                expire_at_ms=body.get("expireAtMs"),
            )
            if updated is None:
                self._send_json(404, {"ok": False, "error": "公告不存在"})
                return
            self._send_json(200, {"ok": True, "notice": updated})
            return

        self._send_json(404, {"ok": False, "error": "not found"})

    # ---------------- DELETE ----------------

    def do_DELETE(self) -> None:
        parsed = urlparse(self.path)
        path = parsed.path.rstrip("/")
        qs = parse_qs(parsed.query)
        if not self._check_auth(qs, allowed_roles=("admin", "member")):
            return

        if path.startswith("/api/notices/"):
            nid = path[len("/api/notices/") :].strip("/")
            if self.server.db.delete_notice(nid):
                self._send_json(200, {"ok": True})
            else:
                self._send_json(404, {"ok": False, "error": "公告不存在"})
            return

        if path.startswith("/api/todos/"):
            tid = path[len("/api/todos/") :].strip("/")
            if self.server.db.delete_todo(tid):
                self._send_json(200, {"ok": True})
            else:
                self._send_json(404, {"ok": False, "error": "待办不存在"})
            return

        self._send_json(404, {"ok": False, "error": "not found"})


def main() -> None:
    host = os.environ.get("FAMILY_BOARD_HOST", "0.0.0.0")
    port = int(os.environ.get("FAMILY_BOARD_PORT", "8780"))
    db_path = os.environ.get("FAMILY_BOARD_DB", str(BASE_DIR / "data" / "family.db"))
    trust_proxy = os.environ.get("FAMILY_TRUST_PROXY", "0").lower() in ("1", "true", "yes")
    wecom_token = os.environ.get("WECOM_TOKEN", "").strip()
    env_token = os.environ.get("FAMILY_BOARD_TOKEN", "").strip()

    db = FamilyBoardDB(db_path)
    srv = FamilyBoardServer((host, port), db=db, token=env_token, trust_proxy=trust_proxy, wecom_token=wecom_token)
    print(f"[family-board] 启动成功：http://{host}:{port}/  数据库：{db_path}", flush=True)
    if not db.is_initialized() and not env_token:
        print("[family-board] 尚未初始化：请直接在浏览器打开首页设置首个家长管理员口令", flush=True)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        srv.server_close()
        db.close()


if __name__ == "__main__":
    main()
