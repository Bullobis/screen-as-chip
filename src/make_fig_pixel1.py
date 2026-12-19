"""make_fig_pixel1.py — 生成 fig_pixel1.png：左=各格子边长下每帧容量（2400×1080）；右=各相机/距离/格子的可解性。"""
import json
import os
import sys

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np

BASE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
R = json.load(open(os.path.join(BASE, "results", "pixel1.json")))


def main():
    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(12.5, 4.8), gridspec_kw=dict(width_ratios=[1, 1.5]))
    plt.rcParams["font.sans-serif"] = ["DejaVu Sans"]

    # 左：容量
    OFFERED = (1, 2, 4, 6, 8, 12)          # App 设置里实际提供的格子边长
    cap = [r for r in R["capacity"] if r.get("device", "").startswith("6.7") and "error" not in r and r["cell"] in OFFERED]
    cells = [r["cell"] for r in cap]
    kd = [r["k_data"] for r in cap]
    bars = ax1.bar([str(c) for c in cells], kd, color=["#39D98A" if c <= 2 else "#5B9DFF" for c in cells])
    ax1.set_yscale("log")
    ax1.set_ylim(500, 3e6)
    ax1.set_xlabel("cell (screen px per bit)")
    ax1.set_ylabel("payload bytes per frame")
    ax1.set_title("2400x1080 screen: capacity vs cell")
    for b, v in zip(bars, kd):
        x16 = f"×16 = {16*v/1048576:.2f} MiB" if v * 16 >= 1048576 else f"×16 = {16*v/1024:.0f} KiB"
        ax1.text(b.get_x() + b.get_width() / 2, v * 1.15, f"{v:,} B\n{x16}", ha="center", va="bottom", fontsize=8)

    # 右：可解性矩阵
    opt = R["optical"]
    cams = []
    for r in opt:
        key = (r["cam"], r["dist"])
        if key not in cams:
            cams.append(key)
    cells2 = [1, 2, 4]
    M = np.full((len(cams), len(cells2)), -1.0)
    for r in opt:
        if r["cell"] not in cells2:
            continue
        i = cams.index((r["cam"], r["dist"]))
        j = cells2.index(r["cell"])
        if r.get("note") == "出画":
            M[i, j] = -1
        else:
            M[i, j] = 1.0 if r["ok"] else 0.0
    ax2.imshow(M, cmap=matplotlib.colors.ListedColormap(["#888888", "#E05A5A", "#39D98A"]), vmin=-1, vmax=1, aspect="auto")
    ax2.set_xticks(range(len(cells2)))
    ax2.set_xticklabels([f"cell={c}" for c in cells2])
    ax2.set_yticks(range(len(cams)))
    labels = []
    for cam, dist in cams:
        r0 = [r for r in opt if r["cam"] == cam and r["dist"] == dist][0]
        labels.append(f"{cam}  {dist}mm  ({r0['cam_px_per_px']:.2f} cam px/px)")
    ax2.set_yticklabels(labels, fontsize=8)
    ax2.set_title("decode OK (green) / fail (red) / out of frame (gray)")
    for i in range(len(cams)):
        for j in range(len(cells2)):
            r = [r for r in opt if (r["cam"], r["dist"]) == cams[i] and r["cell"] == cells2[j]]
            if not r:
                continue
            r = r[0]
            txt = "out" if r.get("note") == "出画" else ("OK" if r["ok"] else f"SER {r['ser']:.2f}%")
            ax2.text(j, i, txt, ha="center", va="center", fontsize=7.5,
                     color="white" if M[i, j] < 1 else "#0F1116")
    plt.tight_layout()
    out = os.path.join(BASE, "results", "fig_pixel1.png")
    plt.savefig(out, dpi=130)
    print("saved", out)


if __name__ == "__main__":
    sys.exit(main())
