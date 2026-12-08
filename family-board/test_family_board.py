#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""family-board 独立服务端单元测试与 HTTP 集成测试。"""
from __future__ import annotations

import json
import os
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from db import FamilyBoardDB, compute_expire_at_ms, parse_quick_text
from server import FamilyBoardServer


class FamilyBoardLogicTest(unittest.TestCase):

    def test_parse_quick_text_prefixes(self):
        self.assertEqual(("notice", "今晚外婆来做饭", True), parse_quick_text("置顶：今晚外婆来做饭"))
        self.assertEqual(("todo", "周六换滤芯", False), parse_quick_text("待办: 周六换滤芯"))
        self.assertEqual(("todo", "买牛奶", False), parse_quick_text("TODO：买牛奶"))
        self.assertEqual(("notice", "快递在门口", False), parse_quick_text("公告：快递在门口"))
        self.assertEqual(("notice", "明天带水杯", False), parse_quick_text("明天带水杯"))

    def test_db_expiry_and_pin_ordering(self):
        with tempfile.TemporaryDirectory() as td:
            db = FamilyBoardDB(os.path.join(td, "test.db"))
            try:
                base = 1_700_000_000_000
                db.add_notice("普通旧公告", author="爸", pinned=False, expire_at_ms=0, at_ms=base)
                db.add_notice("置顶公告", author="妈", pinned=True, expire_at_ms=0, at_ms=base + 100)
                db.add_notice("短命公告", author="爸", pinned=False, expire_at_ms=base + 500, at_ms=base + 200)

                board1, etag1 = db.get_board(at_ms=base + 300)
                self.assertEqual(["置顶公告", "短命公告", "普通旧公告"], [n["content"] for n in board1["notices"]])

                # 过期后自动过滤且 ETag 变化
                board2, etag2 = db.get_board(at_ms=base + 600)
                self.assertEqual(["置顶公告", "普通旧公告"], [n["content"] for n in board2["notices"]])
                self.assertNotEqual(etag1, etag2)
            finally:
                db.close()

    def test_compute_expire_at_ms(self):
        base = 1_700_000_000_000
        self.assertEqual(0, compute_expire_at_ms("forever", base))
        self.assertEqual(base + 3 * 86_400_000, compute_expire_at_ms("3d", base))
        self.assertGreater(compute_expire_at_ms("today", base), base)


class FamilyBoardHttpTest(unittest.TestCase):

    def setUp(self):
        self.td = tempfile.TemporaryDirectory()
        self.db = FamilyBoardDB(os.path.join(self.td.name, "http.db"))
        self.token = "secret-family-token-123456"
        self.srv = FamilyBoardServer(("127.0.0.1", 0), db=self.db, token=self.token)
        self.port = self.srv.server_address[1]
        self.thread = threading.Thread(target=self.srv.serve_forever, daemon=True)
        self.thread.start()
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def tearDown(self):
        self.srv.shutdown()
        self.srv.server_close()
        self.db.close()
        self.td.cleanup()

    def _req(self, method: str, path: str, body: dict | None = None, token: str | None = None, headers: dict | None = None):
        hdrs = dict(headers or {})
        if token is not None:
            hdrs["Authorization"] = f"Bearer {token}"
        raw = None
        if body is not None:
            raw = json.dumps(body).encode("utf-8")
            hdrs["Content-Type"] = "application/json"
        req = urllib.request.Request(f"http://127.0.0.1:{self.port}{path}", data=raw, headers=hdrs, method=method)
        try:
            with self.opener.open(req, timeout=5) as resp:
                data = resp.read()
                return resp.status, dict(resp.headers), json.loads(data.decode("utf-8")) if data else {}
        except urllib.error.HTTPError as e:
            data = e.read()
            parsed = json.loads(data.decode("utf-8")) if data else {}
            return e.code, dict(e.headers), parsed

    def test_healthz_and_auth_and_rate_limit(self):
        st, _, body = self._req("GET", "/healthz")
        self.assertEqual(200, st)
        self.assertTrue(body["ok"])

        for _ in range(5):
            st, _, _ = self._req("GET", "/api/board", token="wrong")
            self.assertEqual(401, st)
        # 第 6 次触发 429 限速锁定
        st, _, _ = self._req("GET", "/api/board", token=self.token)
        self.assertEqual(429, st)

    def test_quick_post_etag_304_and_todo_toggle(self):
        st, _, r1 = self._req("POST", "/api/quick", {"text": "置顶：明天带雨伞", "author": "妈"}, token=self.token)
        self.assertEqual(201, st)
        self.assertEqual("notice", r1["kind"])
        self.assertTrue(r1["notice"]["pinned"])

        st, _, r2 = self._req("POST", "/api/quick", {"text": "待办：洗水杯", "author": "爸"}, token=self.token)
        self.assertEqual(201, st)
        self.assertEqual("todo", r2["kind"])
        tid = r2["todo"]["id"]

        st, hdrs, board = self._req("GET", "/api/board", token=self.token)
        self.assertEqual(200, st)
        self.assertEqual(1, len(board["notices"]))
        self.assertEqual(1, len(board["todos"]))
        etag = hdrs.get("ETag")
        self.assertTrue(etag)

        # 带相同 ETag 请求应返回 304 Not Modified
        st304, _, _ = self._req("GET", "/api/board", token=self.token, headers={"If-None-Match": etag})
        self.assertEqual(304, st304)

        # 电视端勾选待办完成 -> ETag 变更
        st, _, toggled = self._req("POST", f"/api/todos/{tid}/toggle", {}, token=self.token)
        self.assertEqual(200, st)
        self.assertTrue(toggled["todo"]["done"])

        st2, hdrs2, board2 = self._req("GET", "/api/board", token=self.token, headers={"If-None-Match": etag})
        self.assertEqual(200, st2)
        self.assertNotEqual(etag, hdrs2.get("ETag"))
        self.assertTrue(board2["todos"][0]["done"])

        # 清理已完成待办
        st, _, cleared = self._req("POST", "/api/todos/clear-done", {}, token=self.token)
        self.assertEqual(200, st)
        self.assertEqual(1, cleared["removed"])

    def test_first_run_setup_invites_tv_pairing_and_revoke(self):
        # 1. 未初始化状态
        st, _, info = self._req("GET", "/api/auth/status")
        self.assertEqual(200, st)
        self.assertFalse(info["initialized"])

        # 2. 首次初始化设置家长管理员口令（少于 6 位拒绝）
        st, _, _ = self._req("POST", "/api/auth/setup", {"passcode": "12345"})
        self.assertEqual(400, st)
        st, _, setup = self._req("POST", "/api/auth/setup", {"passcode": "family-2026!", "label": "爸爸"})
        self.assertEqual(201, st)
        admin_tok = setup["token"]
        self.assertEqual("admin", setup["device"]["role"])

        # 再次初始化应被拒绝 403
        st, _, _ = self._req("POST", "/api/auth/setup", {"passcode": "another-pw"})
        self.assertEqual(403, st)

        # 3. 用口令登录可签发新 admin token
        st, _, login = self._req("POST", "/api/auth/login", {"passcode": "family-2026!", "label": "爸爸iPad"})
        self.assertEqual(200, st)
        self.assertTrue(login["token"].startswith("fb_"))

        # 4. 管理员生成家人一次性邀请链接并认领
        st, _, inv_r = self._req("POST", "/api/admin/invites", {"kind": "link", "label": "妈妈"}, token=admin_tok)
        self.assertEqual(201, st)
        inv_code = inv_r["invite"]["code"]
        st, _, claimed_m = self._req("POST", "/api/auth/claim", {"code": inv_code})
        self.assertEqual(200, st)
        member_tok = claimed_m["token"]
        self.assertEqual("member", claimed_m["device"]["role"])
        # 同一邀请码二次使用应 401
        st, _, _ = self._req("POST", "/api/auth/claim", {"code": inv_code})
        self.assertEqual(401, st)

        # 家人发待办（自动带作者「妈妈」），但无权调管理员接口
        st, _, td = self._req("POST", "/api/todos", {"title": "买牛奶"}, token=member_tok)
        self.assertEqual(201, st)
        self.assertEqual("妈妈", td["todo"]["author"])
        tid = td["todo"]["id"]
        st, _, _ = self._req("GET", "/api/admin/devices", token=member_tok)
        self.assertEqual(403, st)

        # 5. 管理员生成 6 位电视配对码并认领
        st, _, tv_inv = self._req("POST", "/api/admin/invites", {"kind": "tv", "label": "客厅海信"}, token=admin_tok)
        self.assertEqual(201, st)
        tv_code = tv_inv["invite"]["code"]
        self.assertEqual(6, len(tv_code))
        self.assertTrue(tv_code.isdigit())
        st, _, claimed_tv = self._req("POST", "/api/auth/claim", {"code": tv_code})
        self.assertEqual(200, st)
        tv_tok = claimed_tv["token"]
        tv_id = claimed_tv["device"]["id"]
        self.assertEqual("tv", claimed_tv["device"]["role"])

        # 电视可读看板、可勾选待办，但不能发公告
        st, _, _ = self._req("GET", "/api/board", token=tv_tok)
        self.assertEqual(200, st)
        st, _, _ = self._req("POST", f"/api/todos/{tid}/toggle", {}, token=tv_tok)
        self.assertEqual(200, st)
        st, _, _ = self._req("POST", "/api/notices", {"content": "越权测试"}, token=tv_tok)
        self.assertEqual(403, st)

        # 6. 管理员列出并吊销电视设备 -> 立即 401
        st, _, devs = self._req("GET", "/api/admin/devices", token=admin_tok)
        self.assertEqual(200, st)
        self.assertGreaterEqual(len(devs["devices"]), 4)
        st, _, _ = self._req("POST", f"/api/admin/devices/{tv_id}/revoke", {}, token=admin_tok)
        self.assertEqual(200, st)
        st, _, _ = self._req("GET", "/api/board", token=tv_tok)
        self.assertEqual(401, st)

        # 7. 退出登录自动吊销当前令牌
        st, _, _ = self._req("POST", "/api/auth/logout", {}, token=member_tok)
        self.assertEqual(200, st)
        st, _, _ = self._req("GET", "/api/board", token=member_tok)
        self.assertEqual(401, st)


if __name__ == "__main__":
    unittest.main()
