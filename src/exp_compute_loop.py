"""exp_compute_loop.py — 实验五：屏幕是唯一存储的闭环加法器。

和实验三的区别：实验三的状态在 Python 变量里、屏幕只做校验；这里每一步的输入
**只来自上一帧从屏幕像素里读回来的状态**，没有任何内存变量在帧之间传状态。
（decoded_state -> step() -> render() -> 上屏 -> 截屏 -> decoded_state）

列 i 的状态：a_i, b_i, carry_in_i, sum_i, done_i。每帧只推进一列（进位波向右爬）。
"""
import json
import os
import sys
import numpy as np
from PIL import Image, ImageDraw, ImageFont

sys.path.insert(0, os.path.dirname(__file__))
import screen as scr

OUT = os.path.join(os.path.dirname(__file__), "..", "results")
FR = os.path.join(os.path.dirname(__file__), "..", "frames")
os.makedirs(OUT, exist_ok=True)
os.makedirs(FR, exist_ok=True)

W, H = 1920, 1080
N = 24
COLW = 54
X0 = (W - COLW * N) // 2 + 4
BAND = {"a": (300, 392), "b": (412, 504), "c": (524, 616), "s": (636, 728), "d": (748, 776)}
CA = {"a": (110, 160, 255), "b": (60, 210, 150), "c": (255, 176, 40), "s": (245, 245, 250),
      "d": (120, 200, 255)}
FONT = "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc"
_f = {}


def font(sz):
    if sz not in _f:
        _f[sz] = ImageFont.truetype(FONT, sz)
    return _f[sz]


def render(state, tick, final_value=None, nframes=None):
    canvas = Image.new("RGB", (W, H), (12, 13, 18))
    d = ImageDraw.Draw(canvas)
    d.text((X0, 110), "屏幕是唯一存储：闭环 24 位加法器", font=font(46), fill=(238, 238, 246))
    sub = f"帧 t={tick}" + (f"/{nframes}" if nframes else "") + "   下一帧的输入 = 从这一帧像素读回的状态"
    d.text((X0, 178), sub, font=font(28), fill=(150, 150, 164))
    for key, lab in [("a", "加数 A"), ("b", "加数 B"), ("c", "进位"), ("s", "和   "), ("d", "已算完")]:
        d.text((60, BAND[key][0] + 24), lab, font=font(30), fill=CA[key])
    for i in range(N):
        x = X0 + i * COLW
        y0, y1 = BAND["a"]
        if state["a"][i]:
            canvas.paste(Image.new("RGB", (COLW - 10, y1 - y0), CA["a"]), (x + 5, y0))
        y0, y1 = BAND["b"]
        if state["b"][i]:
            canvas.paste(Image.new("RGB", (COLW - 10, y1 - y0), CA["b"]), (x + 5, y0))
        y0, y1 = BAND["c"]
        if state["carry"][i]:
            canvas.paste(Image.new("RGB", (COLW - 10, y1 - y0), CA["c"]), (x + 5, y0))
        y0, y1 = BAND["s"]
        if state["done"][i] and state["sum"][i]:
            canvas.paste(Image.new("RGB", (COLW - 10, y1 - y0), CA["s"]), (x + 5, y0))
        y0, y1 = BAND["d"]
        if state["done"][i]:
            canvas.paste(Image.new("RGB", (COLW - 10, y1 - y0), CA["d"]), (x + 5, y0))
    d = ImageDraw.Draw(canvas)
    # 下一列（将要推进的列）画个轮廓
    nxt = int(np.argmin(state["done"])) if not state["done"].all() else N
    if nxt < N:
        x = X0 + nxt * COLW
        d.rectangle([x + 1, BAND["a"][0] - 6, x + COLW - 1, BAND["s"][1] + 6],
                    outline=(255, 255, 255), width=2)
    d.text((X0, 830), "低位 → 高位（左起第 0 位为 LSB）；白色细框 = 下一帧要推进的列",
           font=font(24), fill=(130, 132, 146))
    if final_value is not None:
        d.text((X0, 890), f"从屏幕像素读回并解码的和 = {final_value}", font=font(44),
               fill=(255, 255, 255))
    return np.asarray(canvas)


def read_state(cap):
    """从截回来的帧里，把每一列的灯读回来（不做任何推理，纯读像素）。"""
    def on(band, i):
        y0, y1 = BAND[band]
        p = cap[y0 + 8:y1 - 8, X0 + i * COLW + 10:X0 + i * COLW + COLW - 10].astype(np.float32)
        return p

    st = {}
    st["a"] = np.array([on("a", i)[..., 2].mean() > 90 for i in range(N)])
    st["b"] = np.array([on("b", i)[..., 1].mean() > 95 for i in range(N)])
    st["carry"] = np.array([on("c", i)[..., 0].mean() > 110 for i in range(N)])
    st["sum"] = np.array([on("s", i).mean() > 130 for i in range(N)])
    st["done"] = np.array([on("d", i)[..., 2].mean() > 90 for i in range(N)])
    return st


def step(state):
    """元胞自动机的一步：只依赖传入的 state（即上一帧从屏幕读回的状态）。"""
    st = {k: v.copy() for k, v in state.items()}
    todo = np.where(~st["done"])[0]
    if todo.size == 0:
        return st
    i = int(todo[0])
    cin = bool(st["carry"][i])
    a, b = bool(st["a"][i]), bool(st["b"][i])
    st["sum"][i] = a ^ b ^ cin
    if i + 1 < N:
        st["carry"][i + 1] = 1 if (int(a) + int(b) + int(cin)) >= 2 else 0
    st["done"][i] = True
    return st


def value_of(state):
    v = sum(int(x) << i for i, x in enumerate(state["sum"]))
    if state["carry"][N - 1]:
        # 最高列产生的进位
        pass
    return v


def run(a, b):
    scr.ensure(W, H)
    a_bits = np.array([(a >> i) & 1 for i in range(N)], dtype=bool)
    b_bits = np.array([(b >> i) & 1 for i in range(N)], dtype=bool)
    # 初始状态（第 0 帧）：只有 a、b 和 carry[0]=0，done 全 0
    state = {"a": a_bits, "b": b_bits, "carry": np.zeros(N, dtype=bool),
             "sum": np.zeros(N, dtype=bool), "done": np.zeros(N, dtype=bool)}
    img = render(state, 0, nframes=None)
    cap = scr.show_capture(img, rgb=True)
    state = read_state(cap)                      # 第 0 帧上屏后，只认读回来的状态
    log = [{"tick": 0, "done_count": int(state["done"].sum()),
            "state_from_screen": True}]
    Image.fromarray(cap).save(f"{FR}/loop_00.png")
    frames = [cap.copy()]
    tick = 0
    max_ticks = N + 4
    while not state["done"].all() and tick < max_ticks:
        tick += 1
        nxt = step(state)                        # 只吃上一帧读回的 state
        img = render(nxt, tick, nframes=N)
        cap = scr.show_capture(img, rgb=True)    # 真的上屏、真的截回
        back = read_state(cap)                   # 再从像素读回，作为下一轮的 state
        same = all(np.array_equal(back[k], nxt[k]) for k in nxt)
        log.append({"tick": tick, "active_col": int(np.argmax(nxt["done"])),
                    "done_count": int(back["done"].sum()), "readback_matches": bool(same)})
        print(f"tick {tick:2d}  完成列={int(back['done'].sum()):2d}  "
              f"读回与预期一致={'✓' if same else '✗'}")
        state = back
        frames.append(cap.copy())
        Image.fromarray(cap).save(f"{FR}/loop_{tick:02d}.png")

    got = value_of(state)
    final_cap = scr.show_capture(render(state, tick, final_value=got, nframes=N), rgb=True)
    frames.append(final_cap.copy())
    Image.fromarray(final_cap).save(f"{OUT}/adder_loop_final.png")
    ok = bool(got == a + b and bool(state["done"].all()))
    print(f"\n屏幕读回 = {got}  期望 = {a + b}  {'✓ 一致' if ok else '✗ 不一致'}")
    return log, frames, ok, got


def main():
    a, b = 0b101101001011011010010110, 0b001010110100101101101001
    log, frames, ok, got = run(a, b)
    imgs = [Image.fromarray(f).resize((W // 2, H // 2), Image.LANCZOS) for f in frames]
    imgs[0].save(f"{OUT}/adder_loop.gif", save_all=True, append_images=imgs[1:],
                 duration=360, loop=0, optimize=True)
    with open(f"{OUT}/compute_loop.json", "w") as f:
        json.dump({"a": a, "b": b, "bits": N, "result": got, "correct": ok,
                   "all_readback_match": all(x.get("readback_matches", True) for x in log),
                   "log": log}, f, indent=2)
    scr.stop()


if __name__ == "__main__":
    main()