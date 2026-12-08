# 小剧场 · 家庭公告板与待办独立服务（RQ-009）

轻量、零第三方 Python 依赖的独立公网服务端（Python 标准库 + SQLite WAL），可部署在任意公网 VPS、云主机或本机 Docker，供家人手机外网免 VPN 发公告/待办，电视端按 `ETag` 增量拉取（无变化返回 `304`，不唤醒 NAS 硬盘）。

## 快速部署（Docker）

```bash
cd family-board
cp .env.example .env
# 编辑 .env，将 FAMILY_BOARD_TOKEN 改为 24 位以上随机强访问码
docker compose up -d --build
```

验证健康检查：
```bash
curl http://127.0.0.1:8780/healthz
```

> **公网安全建议**：部署在公网 VPS 时，请使用 Nginx / Caddy / Cloudflare Tunnel 前置 HTTPS 反向代理，并将 `.env` 中的 `FAMILY_TRUST_PROXY=1` 保持开启（按真实客户端 IP 限速，连续 5 次错码锁定 5 分钟）。

## 手机端与快捷指令接入

1. **手机网页端**：浏览器打开 `https://你的域名/`，输入访问码后即可管理公告（支持置顶与 `仅今日 / 3天 / 7天 / 长期` 自动过期）与家庭待办，可「添加到主屏幕」。
2. **iOS / 安卓快捷指令一键发帖**：向 `POST https://你的域名/api/quick` 发送 JSON：
   ```json
   {
     "text": "待办：周六换净水器滤芯",
     "author": "妈妈",
     "expiry": "3d"
   }
   ```
   支持的自动分流前缀：`置顶：` / `重要：`（置顶公告）、`公告：` / `备忘：`（普通公告）、`待办：` / `任务：` / `todo:`（家庭待办）。

## 电视端接入

在 8765 控制台「其他设置 → 功能开关」或电视「家长控制 → 系统」中：
1. 开启 **家庭看板（`features.familyBoard`）**；
2. 填入 **服务地址**（如 `https://board.example.com`）与 **访问码**（`FAMILY_BOARD_TOKEN`），保存后 15 秒内电视自动开始增量同步。
