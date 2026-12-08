#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""家庭公告板与待办（RQ-009）SQLite 存储与纯逻辑层。

零第三方依赖，仅使用 Python 标准库（sqlite3 / hashlib / datetime）。
"""
from __future__ import annotations

import datetime
import hashlib
import hmac
import json
import os
import re
import secrets
import sqlite3
import threading
import time
import uuid
from typing import Any


EXPIRY_PRESETS = ("today", "3d", "7d", "forever")

_PREFIX_PATTERNS: list[tuple[str, bool, re.Pattern[str]]] = [
    ("notice", True, re.compile(r"^(?:置顶公告|置顶|重要公告|重要)\s*[:：]\s*(.+)$", re.S)),
    ("todo", False, re.compile(r"^(?:待办|任务|todo|to-do|要做)\s*[:：]\s*(.+)$", re.I | re.S)),
    ("notice", False, re.compile(r"^(?:公告|备忘|备忘录|留言|通知)\s*[:：]\s*(.+)$", re.S)),
]


def now_ms() -> int:
    return int(time.time() * 1000)


def compute_expire_at_ms(preset: str | None, base_ms: int | None = None) -> int:
    """将有效期预设转换为毫秒时间戳（0 表示长期不过期）。"""
    p = (preset or "forever").strip().lower()
    t_ms = now_ms() if base_ms is None else int(base_ms)
    if p in ("", "forever", "none", "0"):
        return 0
    if p == "today":
        dt = datetime.datetime.fromtimestamp(t_ms / 1000.0)
        end_of_day = dt.replace(hour=23, minute=59, second=59, microsecond=999000)
        return int(end_of_day.timestamp() * 1000)
    if p == "3d":
        return t_ms + 3 * 86_400_000
    if p == "7d":
        return t_ms + 7 * 86_400_000
    if p.endswith("d") and p[:-1].isdigit():
        days = max(1, min(365, int(p[:-1])))
        return t_ms + days * 86_400_000
    return 0


def parse_quick_text(
    raw_text: str,
    default_kind: str = "notice",
    default_pinned: bool = False,
) -> tuple[str, str, bool]:
    """解析快捷发帖文本前缀，返回 (kind, content, pinned)。"""
    text = (raw_text or "").strip()
    if not text:
        return default_kind, "", default_pinned
    for kind, pinned, pat in _PREFIX_PATTERNS:
        m = pat.match(text)
        if m:
            body = m.group(1).strip()
            return kind, body, (pinned or default_pinned)
    k = "todo" if (default_kind or "").strip().lower() == "todo" else "notice"
    return k, text, default_pinned


class FamilyBoardDB:
    """线程安全的 SQLite（WAL）家庭公告板数据库。"""

    def __init__(self, db_path: str):
        self.db_path = db_path
        parent = os.path.dirname(os.path.abspath(db_path))
        if parent:
            os.makedirs(parent, exist_ok=True)
        self._lock = threading.RLock()
        self._conn = sqlite3.connect(db_path, check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        with self._lock:
            self._init_schema()

    def close(self) -> None:
        with self._lock:
            self._conn.close()

    def _init_schema(self) -> None:
        self._conn.execute("PRAGMA journal_mode=WAL")
        self._conn.execute("PRAGMA synchronous=NORMAL")
        self._conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS notices (
                id TEXT PRIMARY KEY,
                content TEXT NOT NULL,
                author TEXT NOT NULL DEFAULT '',
                pinned INTEGER NOT NULL DEFAULT 0,
                expire_at_ms INTEGER NOT NULL DEFAULT 0,
                archived INTEGER NOT NULL DEFAULT 0,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS todos (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                author TEXT NOT NULL DEFAULT '',
                done INTEGER NOT NULL DEFAULT 0,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS meta (
                k TEXT PRIMARY KEY,
                v TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS tokens (
                id TEXT PRIMARY KEY,
                token_hash TEXT UNIQUE NOT NULL,
                label TEXT NOT NULL,
                role TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL,
                last_used_at_ms INTEGER NOT NULL DEFAULT 0,
                revoked INTEGER NOT NULL DEFAULT 0
            );
            CREATE TABLE IF NOT EXISTS invites (
                code TEXT PRIMARY KEY,
                kind TEXT NOT NULL,
                label TEXT NOT NULL,
                role TEXT NOT NULL,
                expire_at_ms INTEGER NOT NULL,
                used INTEGER NOT NULL DEFAULT 0,
                created_at_ms INTEGER NOT NULL
            );
            """
        )
        cur = self._conn.execute("SELECT v FROM meta WHERE k='version'").fetchone()
        if cur is None:
            self._conn.execute("INSERT INTO meta(k, v) VALUES('version', '1')")
        self._conn.commit()

    def _bump_version_locked(self) -> int:
        row = self._conn.execute("SELECT v FROM meta WHERE k='version'").fetchone()
        nxt = (int(row["v"]) if row else 0) + 1
        self._conn.execute(
            "INSERT INTO meta(k, v) VALUES('version', ?) "
            "ON CONFLICT(k) DO UPDATE SET v=excluded.v",
            (str(nxt),),
        )
        return nxt

    def _row_to_notice(self, r: sqlite3.Row) -> dict[str, Any]:
        return {
            "id": r["id"],
            "content": r["content"],
            "author": r["author"],
            "pinned": bool(r["pinned"]),
            "expireAtMs": int(r["expire_at_ms"]),
            "createdAtMs": int(r["created_at_ms"]),
            "updatedAtMs": int(r["updated_at_ms"]),
        }

    def _row_to_todo(self, r: sqlite3.Row) -> dict[str, Any]:
        return {
            "id": r["id"],
            "title": r["title"],
            "author": r["author"],
            "done": bool(r["done"]),
            "createdAtMs": int(r["created_at_ms"]),
            "updatedAtMs": int(r["updated_at_ms"]),
        }

    # ---------------- 看板聚合读取 ----------------

    def get_board(self, at_ms: int | None = None, include_expired: bool = False) -> tuple[dict[str, Any], str]:
        """返回 (board_dict, etag_str)。默认自动过滤过期公告。"""
        t_ms = now_ms() if at_ms is None else int(at_ms)
        with self._lock:
            ver_row = self._conn.execute("SELECT v FROM meta WHERE k='version'").fetchone()
            version = int(ver_row["v"]) if ver_row else 1

            if include_expired:
                n_rows = self._conn.execute(
                    "SELECT * FROM notices WHERE archived=0 "
                    "ORDER BY pinned DESC, updated_at_ms DESC"
                ).fetchall()
            else:
                n_rows = self._conn.execute(
                    "SELECT * FROM notices WHERE archived=0 AND (expire_at_ms=0 OR expire_at_ms>?) "
                    "ORDER BY pinned DESC, updated_at_ms DESC",
                    (t_ms,),
                ).fetchall()

            t_rows = self._conn.execute(
                "SELECT * FROM todos ORDER BY done ASC, updated_at_ms DESC"
            ).fetchall()

            notices = [self._row_to_notice(r) for r in n_rows]
            todos = [self._row_to_todo(r) for r in t_rows]

        # ETag 基于有效公告与待办内容本身，确保跨过过期时刻也会立即刷新
        canonical = json.dumps(
            {"v": version, "notices": notices, "todos": todos},
            ensure_ascii=False,
            sort_keys=True,
            separators=(",", ":"),
        )
        etag = f'"{hashlib.sha256(canonical.encode("utf-8")).hexdigest()[:16]}"'
        payload = {
            "version": version,
            "serverTimeMs": t_ms,
            "notices": notices,
            "todos": todos,
        }
        return payload, etag

    # ---------------- 公告 CRUD ----------------

    def add_notice(
        self,
        content: str,
        author: str = "",
        pinned: bool = False,
        expiry_preset: str | None = "forever",
        expire_at_ms: int | None = None,
        at_ms: int | None = None,
    ) -> dict[str, Any]:
        clean = (content or "").strip()
        if not clean:
            raise ValueError("公告内容不能为空")
        if len(clean) > 500:
            clean = clean[:500]
        clean_author = (author or "").strip()[:30]
        t_ms = now_ms() if at_ms is None else int(at_ms)
        exp = int(expire_at_ms) if expire_at_ms is not None else compute_expire_at_ms(expiry_preset, t_ms)
        nid = "n_" + uuid.uuid4().hex[:12]
        with self._lock:
            self._conn.execute(
                "INSERT INTO notices(id, content, author, pinned, expire_at_ms, archived, created_at_ms, updated_at_ms) "
                "VALUES(?, ?, ?, ?, ?, 0, ?, ?)",
                (nid, clean, clean_author, 1 if pinned else 0, exp, t_ms, t_ms),
            )
            self._bump_version_locked()
            self._conn.commit()
            row = self._conn.execute("SELECT * FROM notices WHERE id=?", (nid,)).fetchone()
            return self._row_to_notice(row)

    def update_notice(
        self,
        notice_id: str,
        content: str | None = None,
        author: str | None = None,
        pinned: bool | None = None,
        expiry_preset: str | None = None,
        expire_at_ms: int | None = None,
        at_ms: int | None = None,
    ) -> dict[str, Any] | None:
        t_ms = now_ms() if at_ms is None else int(at_ms)
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM notices WHERE id=? AND archived=0", (notice_id,)
            ).fetchone()
            if row is None:
                return None
            new_content = row["content"] if content is None else (content.strip()[:500] or row["content"])
            new_author = row["author"] if author is None else author.strip()[:30]
            new_pinned = row["pinned"] if pinned is None else (1 if pinned else 0)
            if expire_at_ms is not None:
                new_exp = int(expire_at_ms)
            elif expiry_preset is not None:
                new_exp = compute_expire_at_ms(expiry_preset, t_ms)
            else:
                new_exp = int(row["expire_at_ms"])
            self._conn.execute(
                "UPDATE notices SET content=?, author=?, pinned=?, expire_at_ms=?, updated_at_ms=? WHERE id=?",
                (new_content, new_author, new_pinned, new_exp, t_ms, notice_id),
            )
            self._bump_version_locked()
            self._conn.commit()
            updated = self._conn.execute("SELECT * FROM notices WHERE id=?", (notice_id,)).fetchone()
            return self._row_to_notice(updated)

    def delete_notice(self, notice_id: str) -> bool:
        with self._lock:
            cur = self._conn.execute("DELETE FROM notices WHERE id=?", (notice_id,))
            if cur.rowcount > 0:
                self._bump_version_locked()
                self._conn.commit()
                return True
            return False

    # ---------------- 待办 CRUD ----------------

    def add_todo(
        self,
        title: str,
        author: str = "",
        at_ms: int | None = None,
    ) -> dict[str, Any]:
        clean = (title or "").strip()
        if not clean:
            raise ValueError("待办内容不能为空")
        if len(clean) > 200:
            clean = clean[:200]
        clean_author = (author or "").strip()[:30]
        t_ms = now_ms() if at_ms is None else int(at_ms)
        tid = "t_" + uuid.uuid4().hex[:12]
        with self._lock:
            self._conn.execute(
                "INSERT INTO todos(id, title, author, done, created_at_ms, updated_at_ms) "
                "VALUES(?, ?, ?, 0, ?, ?)",
                (tid, clean, clean_author, t_ms, t_ms),
            )
            self._bump_version_locked()
            self._conn.commit()
            row = self._conn.execute("SELECT * FROM todos WHERE id=?", (tid,)).fetchone()
            return self._row_to_todo(row)

    def toggle_todo(self, todo_id: str, done: bool | None = None, at_ms: int | None = None) -> dict[str, Any] | None:
        t_ms = now_ms() if at_ms is None else int(at_ms)
        with self._lock:
            row = self._conn.execute("SELECT * FROM todos WHERE id=?", (todo_id,)).fetchone()
            if row is None:
                return None
            new_done = (0 if row["done"] else 1) if done is None else (1 if done else 0)
            self._conn.execute(
                "UPDATE todos SET done=?, updated_at_ms=? WHERE id=?",
                (new_done, t_ms, todo_id),
            )
            self._bump_version_locked()
            self._conn.commit()
            updated = self._conn.execute("SELECT * FROM todos WHERE id=?", (todo_id,)).fetchone()
            return self._row_to_todo(updated)

    def delete_todo(self, todo_id: str) -> bool:
        with self._lock:
            cur = self._conn.execute("DELETE FROM todos WHERE id=?", (todo_id,))
            if cur.rowcount > 0:
                self._bump_version_locked()
                self._conn.commit()
                return True
            return False

    def clear_done_todos(self) -> int:
        with self._lock:
            cur = self._conn.execute("DELETE FROM todos WHERE done=1")
            if cur.rowcount > 0:
                self._bump_version_locked()
                self._conn.commit()
            return cur.rowcount

    # ---------------- Auth / Invites / Device Tokens (方案 1) ----------------

    @staticmethod
    def _hash_passcode(passcode: str, salt_hex: str | None = None) -> str:
        salt = bytes.fromhex(salt_hex) if salt_hex else secrets.token_bytes(16)
        dk = hashlib.pbkdf2_hmac("sha256", passcode.encode("utf-8"), salt, 120_000)
        return f"pbkdf2_sha256${salt.hex()}${dk.hex()}"

    @staticmethod
    def _verify_passcode(passcode: str, stored: str) -> bool:
        parts = (stored or "").split("$")
        if len(parts) != 3 or parts[0] != "pbkdf2_sha256":
            return False
        expected = FamilyBoardDB._hash_passcode(passcode, parts[1])
        return hmac.compare_digest(expected, stored)

    @staticmethod
    def _hash_token(raw_token: str) -> str:
        return hashlib.sha256(raw_token.encode("utf-8")).hexdigest()

    def is_initialized(self) -> bool:
        with self._lock:
            row = self._conn.execute("SELECT v FROM meta WHERE k='admin_pass_hash'").fetchone()
            return row is not None and bool(row["v"])

    def setup_admin(self, passcode: str, label: str = "家长管理员") -> dict[str, Any]:
        clean_pw = (passcode or "").strip()
        if len(clean_pw) < 6:
            raise ValueError("管理员口令至少需要 6 位")
        if len(clean_pw) > 128:
            raise ValueError("管理员口令过长")
        with self._lock:
            if self.is_initialized():
                raise PermissionError("已完成初始化，请使用管理员口令登录")
            hashed = self._hash_passcode(clean_pw)
            self._conn.execute(
                "INSERT OR REPLACE INTO meta(k, v) VALUES('admin_pass_hash', ?)",
                (hashed,),
            )
            self._conn.commit()
            return self.issue_device_token(label=(label or "家长管理员"), role="admin")

    def verify_admin_passcode(self, passcode: str) -> bool:
        clean_pw = (passcode or "").strip()
        if not clean_pw:
            return False
        with self._lock:
            row = self._conn.execute("SELECT v FROM meta WHERE k='admin_pass_hash'").fetchone()
            if row is None:
                return False
            return self._verify_passcode(clean_pw, row["v"])

    def change_admin_passcode(self, current_passcode: str, new_passcode: str) -> bool:
        clean_new = (new_passcode or "").strip()
        if len(clean_new) < 6:
            raise ValueError("新口令至少需要 6 位")
        with self._lock:
            if not self.verify_admin_passcode(current_passcode):
                return False
            hashed = self._hash_passcode(clean_new)
            self._conn.execute(
                "INSERT OR REPLACE INTO meta(k, v) VALUES('admin_pass_hash', ?)",
                (hashed,),
            )
            self._conn.commit()
            return True

    def issue_device_token(self, label: str, role: str, at_ms: int | None = None) -> dict[str, Any]:
        clean_role = role if role in ("admin", "member", "tv") else "member"
        clean_label = (label or "").strip()[:30] or (
            "客厅电视" if clean_role == "tv" else ("家长管理员" if clean_role == "admin" else "家人")
        )
        t_ms = now_ms() if at_ms is None else int(at_ms)
        did = "d_" + uuid.uuid4().hex[:12]
        raw_token = "fb_" + secrets.token_urlsafe(24)
        tok_hash = self._hash_token(raw_token)
        with self._lock:
            self._conn.execute(
                "INSERT INTO tokens(id, token_hash, label, role, created_at_ms, last_used_at_ms, revoked) "
                "VALUES(?, ?, ?, ?, ?, ?, 0)",
                (did, tok_hash, clean_label, clean_role, t_ms, t_ms),
            )
            self._conn.commit()
        return {
            "token": raw_token,
            "device": {
                "id": did,
                "label": clean_label,
                "role": clean_role,
                "createdAtMs": t_ms,
                "lastUsedAtMs": t_ms,
            },
        }

    def resolve_token(self, raw_token: str, at_ms: int | None = None) -> dict[str, Any] | None:
        if not raw_token:
            return None
        tok_hash = self._hash_token(raw_token)
        t_ms = now_ms() if at_ms is None else int(at_ms)
        with self._lock:
            row = self._conn.execute(
                "SELECT id, label, role FROM tokens WHERE token_hash=? AND revoked=0",
                (tok_hash,),
            ).fetchone()
            if row is None:
                return None
            self._conn.execute("UPDATE tokens SET last_used_at_ms=? WHERE id=?", (t_ms, row["id"]))
            self._conn.commit()
            return {"id": row["id"], "label": row["label"], "role": row["role"]}

    def list_devices(self) -> list[dict[str, Any]]:
        with self._lock:
            rows = self._conn.execute(
                "SELECT id, label, role, created_at_ms, last_used_at_ms "
                "FROM tokens WHERE revoked=0 ORDER BY created_at_ms DESC"
            ).fetchall()
            return [
                {
                    "id": r["id"],
                    "label": r["label"],
                    "role": r["role"],
                    "createdAtMs": r["created_at_ms"],
                    "lastUsedAtMs": r["last_used_at_ms"],
                }
                for r in rows
            ]

    def revoke_device(self, device_id: str) -> bool:
        with self._lock:
            cur = self._conn.execute("UPDATE tokens SET revoked=1 WHERE id=? AND revoked=0", (device_id,))
            self._conn.commit()
            return cur.rowcount > 0

    def create_invite(
        self,
        kind: str = "link",
        label: str = "",
        ttl_minutes: int | None = None,
        at_ms: int | None = None,
    ) -> dict[str, Any]:
        clean_kind = "tv" if (kind or "").strip().lower() == "tv" else "link"
        role = "tv" if clean_kind == "tv" else "member"
        clean_label = (label or "").strip()[:30] or ("客厅电视" if clean_kind == "tv" else "家人")
        default_ttl = 5 if clean_kind == "tv" else 10
        ttl = max(1, min(1440, int(ttl_minutes) if ttl_minutes is not None else default_ttl))
        t_ms = now_ms() if at_ms is None else int(at_ms)
        exp_ms = t_ms + ttl * 60_000
        with self._lock:
            # 顺手清理已过期的旧邀请码
            self._conn.execute("DELETE FROM invites WHERE used=1 OR expire_at_ms <= ?", (t_ms,))
            for _ in range(10):
                code = (
                    f"{secrets.randbelow(1_000_000):06d}"
                    if clean_kind == "tv"
                    else secrets.token_urlsafe(18)
                )
                exists = self._conn.execute("SELECT 1 FROM invites WHERE code=?", (code,)).fetchone()
                if exists is None:
                    break
            self._conn.execute(
                "INSERT INTO invites(code, kind, label, role, expire_at_ms, used, created_at_ms) "
                "VALUES(?, ?, ?, ?, ?, 0, ?)",
                (code, clean_kind, clean_label, role, exp_ms, t_ms),
            )
            self._conn.commit()
        return {
            "code": code,
            "kind": clean_kind,
            "label": clean_label,
            "role": role,
            "expireAtMs": exp_ms,
            "ttlMinutes": ttl,
        }

    def claim_invite(self, code: str, at_ms: int | None = None) -> dict[str, Any] | None:
        clean_code = (code or "").strip()
        if not clean_code:
            return None
        t_ms = now_ms() if at_ms is None else int(at_ms)
        with self._lock:
            row = self._conn.execute(
                "SELECT code, kind, label, role, expire_at_ms, used FROM invites WHERE code=?",
                (clean_code,),
            ).fetchone()
            if row is None or row["used"] or row["expire_at_ms"] <= t_ms:
                return None
            cur = self._conn.execute(
                "UPDATE invites SET used=1 WHERE code=? AND used=0",
                (clean_code,),
            )
            if cur.rowcount == 0:
                return None
            self._conn.commit()
            return self.issue_device_token(label=row["label"], role=row["role"], at_ms=t_ms)
