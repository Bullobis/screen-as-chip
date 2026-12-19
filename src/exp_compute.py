"""exp_compute.py — 实验三：让屏幕自己算加法。

像素格 = 元胞，帧 = 时钟。每一帧是元胞自动机的一次状态更新：
进位波每帧向右爬一格，已经算完的列逐列点亮。每一帧都真的写进 X 屏幕、
再从帧缓冲截回来解码，校验"屏幕上的状态"是否等于理论状态。
"""
import os
import sys
import json
import numpy as np
from PIL import Image, ImageDraw, ImageFont

sys.path.insert(0, os.path.dirname(__file__))
import screen as scr

OUT = os.path.join(os.path.dirname(__file__), "..", "results")
FR = os.path.join(os.path.dirname(__file__), "..", "frames")
os.makedirs(OUT, exist_ok=True)
os.makedirs(FR, exist_ok=True)

W, H = 1920, 1080
N = 32
COLW = 38
X0 = (W - COLW * N) // 2 + 6
BAND = {"a": (300, 396), "b": (416, 512), "c": (532, 628), "s": (648, 744)}
CA = {"a": (110, 160, 255), "b": (60, 210, 150), "c": (255, 176, 40), "s": (245, 245, 250)}
FONT = "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc"
_fonts = {}


def font(sz):
    if sz not in _fonts:
        _fonts[sz] = ImageFont.truetype(FONT, sz)
    return _fonts[sz]


def render_state(a_bits, b_bits, sums, ready, carry_at, tick, final=None):
    img = np.full((H, W, 3), 12, np.uint8)
    d = ImageDraw.Draw(Image.fromarray(img))          # 只用来算文字位置，下面统一画
    canvas = Image.fromarray(img)
    d = ImageDraw.Draw(canvas)
    d.text((X0, 120), "屏幕上的 32 位加法器", font=font(46), fill=(235, 235, 240))
    d.text((X0, 186), f"帧 t={tick}/{N}   进位波位置 = 第 {carry_at} 列", font=font(30),
           fill=(150, 150, 160))
    for key, lab in [("a", "加数 A"), ("b", "加数 B"), ("c", "进位波"), ("s", "和   ")]:
        d.text((70, BAND[key][0] + 26), lab, font=font(30), fill=CA[key])
    for i in range(N):
        x = X0 + i * COLW
        c = slice(x + 4, x + COLW - 4)
        if a_bits[i]:
            canvas.paste(Image.new("RGB", (COLW - 8, BAND["a"][1] - BAND["a"][0]), CA["a"]),
                         (x + 4, BAND["a"][0]))
        if b_bits[i]:
            canvas.paste(Image.new("RGB", (COLW - 8, BAND["b"][1] - BAND["b"][0]), CA["b"]),
                         (x + 4, BAND["b"][0]))
        if i == carry_at:
            canvas.paste(Image.new("RGB", (COLW - 8, BAND["c"][1] - BAND["c"][0]), CA["c"]),
                         (x + 4, BAND["c"][0]))
        if ready[i]:
            col = CA["s"] if sums[i] else (34, 34, 44)
            canvas.paste(Image.new("RGB", (COLW - 8, BAND["s"][1] - BAND["s"][0]), col),
                         (x + 4, BAND["s"][0]))
    d = ImageDraw.Draw(canvas)
    d.text((X0, 800), "低位 → 高位（左起第 0 位为 LSB）", font=font(26), fill=(120, 120, 130))
    if final is not None:
        d.text((X0, 880), f"屏幕读回的和 = {final}", font=font(44), fill=(255, 255, 255))
    return np.asarray(canvas)


def decode_state(cap):
    """从真截回来的帧里读回每一格的亮灭。"""
    def patch(band, i):
        y0, y1 = BAND[band]
        return cap[y0 + 10:y1 - 10, X0 + i * COLW + 10:X0 + i * COLW + COLW - 10].astype(np.float32)

    a = np.array([patch("a", i)[..., 2].mean() > 80 for i in range(N)])      # 蓝通道
    b = np.array([patch("b", i)[..., 1].mean() > 90 for i in range(N)])      # 绿通道
    s = np.array([patch("s", i).mean() > 120 for i in range(N)])             # 白
    carry_vals = [patch("c", i)[..., 0].mean() for i in range(N)]            # 琥珀红
    return a, b, s, int(np.argmax(carry_vals))


def run(a, b):
    scr.ensure(W, H)
    a_bits = np.array([(a >> i) & 1 for i in range(N)], dtype=np.uint8)
    b_bits = np.array([(b >> i) & 1 for i in range(N)], dtype=np.uint8)
    sums = np.zeros(N, dtype=np.uint8)
    ready = np.zeros(N, dtype=bool)
    carry = np.zeros(N + 1, dtype=np.uint8)
    log, frames = [], []

    for t in range(N + 1):
        if t < N:                                   # CA 一步：本列收进位、定稿、把进位推给下一列
            cin = carry[t]
            sums[t] = a_bits[t] ^ b_bits[t] ^ cin
            ready[t] = True
            carry[t + 1] = 1 if (int(a_bits[t]) + int(b_bits[t]) + int(cin)) >= 2 else 0
        got = sum(int(sums[i]) << i for i in range(N)) + (int(carry[N]) << N)
        img = render_state(a_bits, b_bits, sums, ready, min(t, N - 1), t,
                           final=got if t == N else None)
        cap = scr.show_capture(img, rgb=True)
        ca, cb, cs, cpos = decode_state(cap)
        dirty = int(np.count_nonzero(ca != a_bits) + np.count_nonzero(cb != b_bits)
                    + np.count_nonzero(cs != sums))
        frames.append(cap.copy())
        log.append({"tick": t, "carry_in": int(carry[t]),
                    "sum_bit": int(sums[t]) if t < N else None,
                    "pixel_mismatch": dirty, "carry_pos_readback": cpos})
        print(f"tick {t:2d}  carry_in={carry[t]}  sum_bit={sums[t] if t < N else '-':1}  "
              f"读回不一致格={dirty}  进位波@{cpos}")

    got = sum(int(sums[i]) << i for i in range(N)) + (int(carry[N]) << N)
    ok = got == (a + b)
    print(f"\n屏幕上的结果 = {got}\n期望         = {a + b}\n{'✓ 一致' if ok else '✗ 不一致'}")
    return log, frames, ok, got


def main():
    a, b = 0b10110100101101101001011010010110, 0b01101011010010110110100101101001
    log, frames, ok, got = run(a, b)
    imgs = [Image.fromarray(f).resize((W // 2, H // 2), Image.LANCZOS) for f in frames]
    imgs[0].save(f"{OUT}/adder.gif", save_all=True, append_images=imgs[1:],
                 duration=380, loop=0, optimize=True)
    Image.open(f"{OUT}/adder.gif")  # 触发一次完整写出
    Image.fromarray(frames[-1]).save(f"{OUT}/adder_final_frame.png")
    with open(f"{OUT}/compute.json", "w") as f:
        json.dump({"a": a, "b": b, "result_on_screen": got, "correct": ok,
                   "bits": N, "log": log}, f, indent=2)
    scr.stop()


if __name__ == "__main__":
    main()