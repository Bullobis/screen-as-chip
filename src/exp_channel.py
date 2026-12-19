"""exp_channel.py — 实验二：把屏幕当存储介质、用相机去读，到底还能装多少。

屏幕 -> 自由空间 -> 镜头（离焦）-> 传感器（欠采样）-> 噪声/JPEG -> 网格复原 -> 判决
二维扫描：格子尺寸 cell（px） × 离焦模糊 sigma（px），每个格子装 bpp 位。
输出符号错误率 SER，以及 SER<1e-3 时的可用容量。
"""
import io
import json
import os
import sys
import numpy as np
from PIL import Image, ImageFilter

sys.path.insert(0, os.path.dirname(__file__))

OUT = os.path.join(os.path.dirname(__file__), "..", "results")
os.makedirs(OUT, exist_ok=True)
W, H, M = 1920, 1080, 8


def channel(img, sigma, cam=2.0, noise=3.0, jpeg=88):
    im = Image.fromarray(img)
    if sigma > 0:
        im = im.filter(ImageFilter.GaussianBlur(sigma))          # 离焦 + 像素孔径
    cw, ch = int(W * cam), int(H * cam)
    im = im.resize((cw, ch), Image.BOX)                          # 传感器欠采样
    a = np.asarray(im, np.float32) + np.random.default_rng(3).normal(0, noise, (ch, cw))
    im = Image.fromarray(np.clip(a, 0, 255).astype(np.uint8))
    if jpeg:
        buf = io.BytesIO()
        im.save(buf, "JPEG", quality=jpeg)                       # 压缩伪影
        im = Image.open(io.BytesIO(buf.getvalue()))
    return np.asarray(im.convert("L").resize((W, H), Image.BICUBIC))  # 接收端网格复原


def frame_for(cell, bpp, levels, rng):
    gw, gh = (W - 2 * M) // cell, (H - 2 * M) // cell
    n = gw * gh * bpp
    bits = rng.integers(0, 2, n, dtype=np.uint8)
    vals = bits.reshape(-1, bpp) @ (1 << np.arange(bpp - 1, -1, -1)) if bpp else bits
    step = 255 // (levels - 1)
    small = (vals.astype(np.uint8) * step).reshape(gh, gw)
    big = np.array(Image.fromarray(small).resize((gw * cell, gh * cell), Image.NEAREST))
    frame = np.zeros((H, W), np.uint8)
    frame[M:M + big.shape[0], M:M + big.shape[1]] = big
    return frame, small


def ser_of(small, recv, cell, levels):
    step = 255 // (levels - 1)
    gh, gw = small.shape
    r = recv[M:M + gh * cell, M:M + gw * cell]
    r = r.reshape(gh, cell, gw, cell).mean(axis=(1, 3))
    rq = np.clip(np.rint(r / step), 0, levels - 1)
    sq = np.clip(np.rint(small.astype(np.float32) / step), 0, levels - 1)   # small 存的是灰度值
    return float(np.count_nonzero(rq != sq)) / sq.size


def main():
    rng = np.random.default_rng(42)
    rows = []
    for sigma in [0.5, 1.0, 1.5, 2.5]:
        for cell in [1, 2, 3, 4, 6, 8, 12, 16]:
            for bpp in [1, 2, 3, 4]:
                levels = 2 ** bpp
                frame, small = frame_for(cell, bpp, levels, rng)
                recv = channel(frame, sigma, cam=2.0)
                s = ser_of(small, recv, cell, levels)
                raw = small.size * bpp / 8
                rows.append(dict(sigma=sigma, cell=cell, bpp=bpp, ser=s,
                                 raw_bytes=raw, usable_bytes=raw if s < 1e-3 else 0.0))
                print(f"sigma={sigma}  cell={cell:2d}px  {bpp}bit/格  SER={s*100:7.3f}%  "
                      f"裸容量={raw/1024:7.1f} KiB")
        print()
    with open(f"{OUT}/channel.json", "w") as f:
        json.dump(rows, f, indent=2)


if __name__ == "__main__":
    main()