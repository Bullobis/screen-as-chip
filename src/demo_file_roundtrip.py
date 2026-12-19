"""demo_file_roundtrip.py — 真的把一个文件写进屏幕再读回来（不是随机字节，是给人看的文字）。"""
import hashlib
import os
import sys
import numpy as np
from PIL import Image

sys.path.insert(0, os.path.dirname(__file__))
import screen as scr
import codec

OUT = os.path.join(os.path.dirname(__file__), "..", "results")
TEXT = ("把屏幕当芯片：把每个像素当一个存储位。\n"
        "这句话现在就存在这一帧的 1080p 像素里，\n"
        "它经过 X server 合成、帧缓冲、截屏，再逐位解码回来。\n"
        "screen-as-chip / 2026-12-18\n")


def main():
    raw = TEXT.encode("utf-8")
    print(f"原文 {len(raw)} 字节，sha256={hashlib.sha256(raw).hexdigest()[:16]}")
    img = codec.encode(raw, 1920, 1080, 2)
    scr.ensure(1920, 1080)
    cap = scr.show_capture(img)
    back, info = codec.decode(cap[:1080, :1920], 2)
    ok = back == raw
    print(f"读回 {len(back)} 字节，CRC={'通过' if info.get('ok') else '失败'}，"
          f"sha256 一致={ok}")
    print("---- 从屏幕读回的文本 ----")
    print(back.decode("utf-8"))

    Image.fromarray(cap[:1080, :1920]).save(f"{OUT}/file_frame_capture.png")
    crop = cap[40:140, 1300:1500]
    Image.fromarray(crop).resize((800, 400), Image.NEAREST).save(f"{OUT}/zoom_pixels.png")
    scr.stop()


if __name__ == "__main__":
    main()