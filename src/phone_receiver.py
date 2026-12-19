"""phone_receiver.py — 手机接收端：从一张照片或一段录像里，把屏幕上的文件读回来。

用法:
  python3 phone_receiver.py <视频或照片> [-o 输出目录] [--v1-only]

自动识别：
  · 协议 v2（App / screenlink.py 生成的帧）：白框拉正 -> 盲同步枚举列数 -> 帧头读出 cols/rows
    -> 逐格采样判决 -> CRC32 -> 分块 Reed-Solomon 纠错 -> 拼清单 -> SHA-256。
  · 协议 v1（第一轮的固定 1920×1080 帧）：v2 同步不上时自动回退到 v1 解码。
同一帧号可能被拍到多次，优先保留帧头 CRC 通过的那一次。
"""
import argparse
import os
import sys

import cv2
import numpy as np

sys.path.insert(0, os.path.dirname(__file__))
import camcodec as cc
import manifest as mf
import screenlink as sl

VIDEO_EXT = (".mp4", ".mov", ".avi", ".mkv", ".m4v", ".webm")


def decode_any(gray, legacy=True):
    """一张灰度照片 -> (coded_bytes | None, info)。info 含 ok / idx / n / proto / cols / rows。"""
    data, info = sl.decode_gray(gray)
    if data is not None:
        info = dict(info)
        info["proto"] = "v2"
        return data, info
    if not legacy:
        return None, info
    quad = cc.find_screen_quad(gray)
    if quad is None:
        return None, {"ok": False, "reason": "no quad"}
    warped = cc.warp_to_screen(gray, quad)
    d1, i1 = cc.decode_warped(warped, 4, 1)
    if d1 is not None:
        i1 = dict(i1)
        i1["proto"] = "v1"
        rows, cols = cc.grid_shape(4)
        i1["cols"], i1["rows"] = cols, rows
        return d1, i1
    return None, info


def collect(source, legacy=True):
    """source: 照片或录像路径。返回 ({idx: coded_bytes}, meta)。"""
    frames, fok, geom = {}, {}, {}
    ext = os.path.splitext(source)[1].lower()
    is_video = ext in VIDEO_EXT
    n_read = 0

    def take(gray):
        data, info = decode_any(gray, legacy)
        if data is None or info.get("idx") is None:
            return
        idx = info["idx"]
        if idx not in frames or (info.get("ok") and not fok.get(idx, False)):
            frames[idx] = data
            fok[idx] = bool(info.get("ok"))
            geom[idx] = (info.get("proto"), info.get("cols"), info.get("rows"))

    if is_video:
        cap = cv2.VideoCapture(source)
        if cap.isOpened():
            while True:
                ok, frame = cap.read()
                if not ok:
                    break
                n_read += 1
                take(cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY))
            cap.release()
    elif os.path.exists(source):
        img = cv2.imread(source, cv2.IMREAD_GRAYSCALE)
        if img is not None:
            n_read = 1
            take(img)
    return frames, {"is_video": is_video, "n_read": n_read, "geom": geom}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("source")
    ap.add_argument("-o", "--outdir", default="recovered")
    ap.add_argument("--v1-only", action="store_true", help="只按第一轮 v1 协议解码")
    ap.add_argument("--nsym", type=int, default=32)
    ap.add_argument("--k", type=int, default=223)
    args = ap.parse_args()

    frames, meta = collect(args.source, legacy=not args.v1_only)
    g0 = meta["geom"].get(0) or (next(iter(meta["geom"].values())) if meta["geom"] else None)
    geo_txt = f"  网格 {g0[1]}×{g0[2]}（协议 {g0[0]}）" if g0 else ""
    print(f"读入 {meta['n_read']} 帧，解出 {len(frames)} 个屏幕帧号: {sorted(frames)}{geo_txt}")
    if not frames:
        print("没有解出任何帧")
        sys.exit(1)

    blob = mf.decode_frames(frames, nsym=args.nsym, k=args.k)
    man = mf.unpack(blob)
    if man is None:
        print("未能直接解析 manifest（可能缺少第 0 帧）")
        sys.exit(2)
    print(f"文件名={man['name']}  长度={man['size']} 字节  收齐={man['got']} 字节  "
          f"sha256={'一致 ✓' if man['sha_ok'] else '不一致 ✗'}")
    if not man["sha_ok"]:
        sys.exit(3)
    os.makedirs(args.outdir, exist_ok=True)
    out = os.path.join(args.outdir, os.path.basename(man["name"]))
    with open(out, "wb") as f:
        f.write(man["data"])
    print("已写出:", out)


if __name__ == "__main__":
    main()