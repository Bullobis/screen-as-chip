"""exp_storage.py — 实验一：把屏幕当存储器，逐位回环并测量误码率。

每个数据点都是：生成随机载荷 -> 编码成像素电平 -> 真的写进 X 屏幕 ->
真的从帧缓冲截回来 -> 解码 -> 比对 SHA256 / CRC32。
"""
import json
import os
import sys
import numpy as np
from PIL import Image

sys.path.insert(0, os.path.dirname(__file__))
import screen as scr
import codec

OUT = os.path.join(os.path.dirname(__file__), "..", "results")
os.makedirs(OUT, exist_ok=True)
rng = np.random.default_rng(20261218)


def ber(a, b):
    a = np.frombuffer(a, np.uint8)
    b = np.frombuffer(b, np.uint8)
    n = min(a.size, b.size)
    return int(np.count_nonzero(a[:n] != b[:n])), n * 8


def roundtrip(W, H, levels, nbytes=None):
    cap = codec.fit(W, H, levels)
    nbytes = nbytes or cap // 8
    payload = rng.integers(0, 256, nbytes, dtype=np.uint8).tobytes()
    img = codec.encode(payload, W, H, levels)
    scr.ensure(W, H)
    cap_img = scr.show_capture(img)
    back, info = codec.decode(cap_img[:H, :W], levels)
    if back is None:                       # 帧头都没解出来，按全错算
        err, nbits = len(payload) * 8, len(payload) * 8
    else:
        err, nbits = ber(payload, back)
    exact_px = int(np.count_nonzero(cap_img[:H, :W] != img))
    return dict(W=W, H=H, levels=levels, bits_per_px=int(round(np.log2(levels))),
                payload_bytes=len(payload), capacity_bytes=cap // 8,
                bit_errors=err, ber=err / max(nbits, 1),
                pixel_mismatch=exact_px, crc_ok=bool(info.get("ok")),
                byte_exact=bool(back == payload))


def main():
    scr.start(3840, 2160)
    res = {"cases": [], "rgb": None}

    # A. 二值 1 px = 1 bit
    for (W, H) in [(1920, 1080), (3840, 2160)]:
        r = roundtrip(W, H, 2)
        res["cases"].append(r)
        print(f"[1bit] {W}x{H}: {r['payload_bytes']/1024:.1f} KiB  "
              f"BER={r['ber']:.2e}  CRC={r['crc_ok']}  px_mismatch={r['pixel_mismatch']}")
        if W == 1920:
            scr.ensure(W, H)
            Image.fromarray(codec.encode(bytes(rng.integers(0, 256, 4096, dtype=np.uint8)),
                                         W, H, 2)).save(f"{OUT}/frame_1080p_1bit.png")

    # B. 每像素多电平：1..8 bit/px
    for levels in [2, 4, 8, 16, 64, 256]:
        r = roundtrip(1920, 1080, levels)
        res["cases"].append(r)
        print(f"[{int(np.log2(levels))}bit] 1080p: {r['payload_bytes']/1024:.2f} KiB  "
              f"BER={r['ber']:.2e}  CRC={r['crc_ok']}  px_mismatch={r['pixel_mismatch']}")

    # C. RGB 三通道同时用
    scr.ensure(1920, 1080)
    planes = [codec.encode(rng.integers(0, 256, 200000, dtype=np.uint8).tobytes(), 1920, 1080, 256)
              for _ in range(3)]
    rgb = np.dstack(planes)
    pr = scr.put(rgb)
    try:
        cap = scr.capture_rgb()
    finally:
        pr.terminate(); pr.wait(); import time; time.sleep(0.1)
    ok = [bool(codec.decode(cap[:1080, :1920, c], 256)[1].get("ok")) for c in range(3)]
    res["rgb"] = {"channels_decoded_ok": ok, "payload_bytes_per_channel": 200000}
    print("[rgb] 3x200kB 三通道 CRC:", ok)

    # 保存一张真实截图，给人看"屏幕上的数据长什么样"
    scr.ensure(1920, 1080)
    img = codec.encode(rng.integers(0, 256, 60000, dtype=np.uint8).tobytes(), 1920, 1080, 2)
    cap = scr.show_capture(img)
    Image.fromarray(cap[:1080, :1920]).save(f"{OUT}/capture_1080p_1bit.png")

    scr.stop()
    with open(f"{OUT}/storage.json", "w") as f:
        json.dump(res, f, indent=2, ensure_ascii=False)


if __name__ == "__main__":
    main()