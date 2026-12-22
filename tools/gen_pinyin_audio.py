#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""为 RQ-016 一年级 63 项标准拼音批量生成普通话标准音频（MP3）并可选上传至 NAS。

直接解析 app/src/main/kotlin/com/family/curated/data/builtin/Pinyin.kt，保持单一事实来源。

用法：
    uv run --with edge-tts python tools/gen_pinyin_audio.py
    uv run --with edge-tts --with pysmb python tools/gen_pinyin_audio.py --upload
"""
import argparse
import asyncio
import io
import json
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PINYIN_KT = os.path.join(
    ROOT, "app", "src", "main", "kotlin", "com", "family", "curated", "data", "builtin", "Pinyin.kt"
)
DEFAULT_OUT = os.path.join(ROOT, ".workbuddy", "tmp", "pinyin_audio")
DEFAULT_CREDS = os.path.join(ROOT, ".workbuddy", "tmp", "bk-20261117", "tv.json")
REMOTE_DIR = "curated/audio/pinyin"

ENTRY_RE = re.compile(
    r'py\(\s*"([^"]+)"\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"\s*,\s*'
    r'"([^"]+)"\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"\s*\)',
    re.S,
)


def parse_entries():
    text = io.open(PINYIN_KT, encoding="utf-8").read()
    entries = []
    for m in ENTRY_RE.finditer(text):
        key, symbol, _cat, _tones, _rhyme, _ex, _tip, tts = m.groups()
        entries.append((key, symbol, tts))
    return entries


async def generate_all(entries, out_dir, voice, rate, concurrency, force):
    import edge_tts

    os.makedirs(out_dir, exist_ok=True)
    sem = asyncio.Semaphore(concurrency)

    async def gen_one(key, symbol, tts_text):
        fname = f"py_{key}.mp3"
        dest = os.path.join(out_dir, fname)
        if not force and os.path.exists(dest) and os.path.getsize(dest) > 1000:
            return fname, os.path.getsize(dest), "cached"
        async with sem:
            last_err = None
            for attempt in range(3):
                try:
                    comm = edge_tts.Communicate(tts_text, voice, rate=rate)
                    await comm.save(dest)
                    size = os.path.getsize(dest)
                    if size > 1000:
                        return fname, size, "ok"
                    last_err = RuntimeError(f"file too small: {size}")
                except Exception as e:
                    last_err = e
                    await asyncio.sleep(1.0 * (attempt + 1))
            raise RuntimeError(f"Failed to generate {fname} ({symbol}): {last_err}")

    results = await asyncio.gather(*(gen_one(k, s, t) for k, s, t in entries))
    return results


def ensure_smb_dir(conn, share, rel_dir):
    parts = [p for p in rel_dir.strip("/").split("/") if p]
    cur = ""
    for p in parts:
        cur = f"{cur}/{p}" if cur else p
        try:
            conn.listPath(share, cur)
        except Exception:
            conn.createDirectory(share, cur)


def upload_to_nas(out_dir, entries, creds_path, share):
    from smb.SMBConnection import SMBConnection

    cfg = json.load(io.open(creds_path, encoding="utf-8"))
    nas = cfg["nas"]
    conn = SMBConnection(
        nas["user"], nas["password"], "kidtv-gen", nas["host"], use_ntlm_v2=True
    )
    ok = conn.connect(nas["host"], int(nas.get("port", 445)), timeout=15)
    if not ok:
        raise RuntimeError("SMB connect failed")
    try:
        ensure_smb_dir(conn, share, REMOTE_DIR)
        uploaded = 0
        for key, _symbol, _tts in entries:
            fname = f"py_{key}.mp3"
            local = os.path.join(out_dir, fname)
            remote = f"{REMOTE_DIR}/{fname}"
            with open(local, "rb") as f:
                conn.storeFile(share, remote, f)
            uploaded += 1
        return uploaded
    finally:
        conn.close()


def main():
    ap = argparse.ArgumentParser(description="Generate 63 Mandarin Pinyin MP3s and optionally upload to NAS")
    ap.add_argument("--out", default=DEFAULT_OUT, help="Local output directory")
    ap.add_argument("--voice", default="zh-CN-XiaoxiaoNeural", help="Edge TTS voice")
    ap.add_argument("--rate", default="-12%", help="Speech rate")
    ap.add_argument("--concurrency", type=int, default=4, help="Parallel TTS jobs")
    ap.add_argument("--force", action="store_true", help="Regenerate existing MP3s")
    ap.add_argument("--upload", action="store_true", help="Upload generated MP3s to NAS")
    ap.add_argument("--creds", default=DEFAULT_CREDS, help="Path to tv.json with nas credentials")
    ap.add_argument("--share", default="data", help="Target NAS share")
    args = ap.parse_args()

    entries = parse_entries()
    if len(entries) != 63:
        print(f"ERROR: expected 63 entries in Pinyin.kt, got {len(entries)}", file=sys.stderr)
        sys.exit(1)

    print(f"Parsed {len(entries)} Pinyin items from Pinyin.kt")
    results = asyncio.run(
        generate_all(entries, args.out, args.voice, args.rate, args.concurrency, args.force)
    )
    total_kb = sum(sz for _, sz, _ in results) / 1024.0
    new_cnt = sum(1 for _, _, st in results if st == "ok")
    cached_cnt = sum(1 for _, _, st in results if st == "cached")
    print(f"Generated {new_cnt} new, {cached_cnt} cached ({total_kb:.1f} KB total) in {args.out}")

    if args.upload:
        n = upload_to_nas(args.out, entries, args.creds, args.share)
        print(f"Uploaded {n} MP3 files to {args.share}:/{REMOTE_DIR}/")


if __name__ == "__main__":
    main()
