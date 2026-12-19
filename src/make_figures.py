"""make_figures.py — 出图：容量、通道、状态寿命、面密度对比。"""
import json
import os
import sys
import numpy as np
import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
from matplotlib import font_manager

HERE = os.path.dirname(__file__)
OUT = os.path.join(HERE, "..", "results")
sys.path.insert(0, HERE)

CJK = "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc"
font_manager.fontManager.addfont(CJK)
plt.rcParams["font.family"] = font_manager.FontProperties(fname=CJK).get_name()
plt.rcParams["axes.unicode_minus"] = False
plt.rcParams["figure.facecolor"] = "#0f1116"
plt.rcParams["axes.facecolor"] = "#0f1116"
plt.rcParams["axes.edgecolor"] = "#3a3f4b"
plt.rcParams["text.color"] = "#e8e8ee"
plt.rcParams["axes.labelcolor"] = "#c9c9d4"
plt.rcParams["xtick.color"] = "#9a9aa8"
plt.rcParams["ytick.color"] = "#9a9aa8"
ACC = ["#5b9dff", "#39d98a", "#ffb020", "#ff6b6b", "#b06bff"]

RES = {"1080p": (1920, 1080), "1440p": (2560, 1440), "4K": (3840, 2160), "8K": (7680, 4320)}


_F = {}


def font(sz):
    if sz not in _F:
        from PIL import ImageFont
        _F[sz] = ImageFont.truetype(CJK, sz)
    return _F[sz]


def fig_capacity():
    labels = list(RES)
    fig, ax = plt.subplots(figsize=(9, 5.2), dpi=150)
    width = 0.26
    for k, bpp in enumerate([1, 8, 24]):
        vals = [RES[n][0] * RES[n][1] * bpp / 8 / 1048576 for n in labels]
        bars = ax.bar(np.arange(len(labels)) + (k - 1) * width, vals, width,
                      label=f"{bpp} bit/像素", color=ACC[k])
        for x, v in zip(np.arange(len(labels)) + (k - 1) * width, vals):
            ax.text(x, v * 1.08, f"{v:.2f}", ha="center", va="bottom", fontsize=9,
                    color=ACC[k])
    ax.set_yscale("log")
    ax.set_ylabel("单帧容量（MiB，对数轴）")
    ax.set_xticks(np.arange(len(labels)))
    ax.set_xticklabels([f"{n}\n{RES[n][0]}×{RES[n][1]}" for n in labels])
    ax.set_title("一帧画面能装多少数据：屏幕容量 = 分辨率 × 每像素比特数", fontsize=13, pad=14)
    ax.grid(axis="y", color="#252a33", lw=0.8)
    ax.set_axisbelow(True)
    for s in ("top", "right"):
        ax.spines[s].set_visible(False)
    ax.legend(frameon=False, loc="upper left")
    fig.tight_layout()
    fig.savefig(f"{OUT}/fig_capacity.png")
    plt.close(fig)


def fig_density():
    # 面密度：bit / cm²
    ppi = 163.4                                    # 27" 4K
    px_per_cm2 = (ppi / 2.54) ** 2
    screen = px_per_cm2 * 24
    hdd = 3e12 * 8 / 132                           # 3TB/盘片，盘片双面有效面积≈132cm²
    nand = 28.5 * 1e9 * 100                        # 28.5 Gb/mm² -> bit/cm²
    paper = 13.0                                   # A4 约 1000 字符
    names = ["纸张（手写）", "屏幕（24bit/像素）", "机械硬盘 HAMR", "3D NAND QLC"]
    vals = [paper, screen, hdd, nand]
    colors = ["#6b7280", ACC[0], ACC[2], ACC[1]]
    fig, ax = plt.subplots(figsize=(9, 4.6), dpi=150)
    bars = ax.barh(names, vals, color=colors, height=0.55)
    ax.set_xscale("log")
    ax.set_xlabel("面密度（bit / cm²，对数轴）")
    for b, v in zip(bars, vals):
        ax.text(v * 1.5, b.get_y() + b.get_height() / 2, f"{v:.2e}", va="center",
                fontsize=10, color="#e8e8ee")
    ax.set_xlim(1, 1e13)
    ax.grid(axis="x", color="#252a33", lw=0.8)
    ax.set_axisbelow(True)
    for s in ("top", "right"):
        ax.spines[s].set_visible(False)
    ax.set_title("同样 1 cm² 能存多少位：屏幕比机械硬盘低 6 个数量级，比 NAND 低 7 个数量级", fontsize=12.5, pad=12)
    fig.tight_layout()
    fig.savefig(f"{OUT}/fig_density.png")
    plt.close(fig)


def fig_channel():
    rows = json.load(open(f"{OUT}/channel.json"))
    sigmas = sorted({r["sigma"] for r in rows})
    cells = sorted({r["cell"] for r in rows})
    fig, axes = plt.subplots(1, 2, figsize=(12.4, 4.8), dpi=150,
                             gridspec_kw={"width_ratios": [1.15, 1]})

    ax = axes[0]
    for j, bpp in enumerate([1, 2]):
        M = np.zeros((len(cells), len(sigmas)))
        for r in rows:
            if r["bpp"] == bpp:
                M[cells.index(r["cell"]), sigmas.index(r["sigma"])] = r["ser"] * 100
        sub = ax if j == 0 else axes[1]
        im = sub.imshow(M, origin="lower", cmap="magma", aspect="auto",
                        norm=matplotlib.colors.LogNorm(vmin=0.01, vmax=100))
        sub.set_xticks(range(len(sigmas)))
        sub.set_xticklabels([f"{s}px" for s in sigmas])
        sub.set_yticks(range(len(cells)))
        sub.set_yticklabels([f"{c}px" for c in cells])
        sub.set_xlabel("离焦模糊 sigma（屏幕像素）")
        sub.set_ylabel("格子边长")
        sub.set_title(f"{'1 bit/格' if bpp == 1 else '2 bit/格'} 的符号错误率 %", fontsize=11)
        for i in range(len(cells)):
            for k in range(len(sigmas)):
                v = M[i, k]
                sub.text(k, i, f"{v:.2g}", ha="center", va="center", fontsize=7.5,
                         color="#ffffff" if v < 10 else "#111111")

    axes[0].figure.colorbar(im, ax=axes, fraction=0.024, pad=0.02,
                            label="SER %（对数）")
    fig.suptitle("用相机读屏：格子要多大、能装几位（相机 2 像素/屏幕像素）",
                 fontsize=13, y=1.02)
    fig.savefig(f"{OUT}/fig_channel.png", bbox_inches="tight")
    plt.close(fig)


def fig_latch():
    stages = [
        ("GPU 帧缓冲（DRAM）", 1e9, "只要不断电就一直在；断电即失"),
        ("单行栅极选通", 15e-6, "1080p@60Hz：每行只有 15 µs"),
        ("像素存储电容 Cs", 16.7e-3, "保持一整帧，靠 TFT 关断漏电 <1 pA"),
        ("液晶分子取向余像", 5.0, "断电后缓慢松弛，秒级"),
        ("OLED 烧屏", 1.4e7, "≈4000 小时后永久留痕，但不可擦写"),
    ]
    fig, ax = plt.subplots(figsize=(10, 4.2), dpi=150)
    for i, (name, t, note) in enumerate(stages):
        ax.barh(i, t, color=ACC[i % len(ACC)], height=0.5)
        ax.text(t * 1.6, i, f"{t:.3g} s", va="center", fontsize=9.5)
        ax.text(t * 1.6, i - 0.28, note, va="center", fontsize=8, color="#8f93a3")
    ax.set_yticks(range(len(stages)))
    ax.set_yticklabels([s[0] for s in stages])
    ax.set_xscale("log")
    ax.set_xlim(1e-9, 1e11)
    ax.set_xlabel("信息在该层能停留多久（秒，对数轴）")
    ax.grid(axis="x", color="#252a33", lw=0.8)
    ax.set_axisbelow(True)
    for s in ("top", "right"):
        ax.spines[s].set_visible(False)
    ax.set_title("“屏幕在存东西”到底存在哪一层：真正锁住电荷的时间是 16.7 ms", fontsize=12.5, pad=12)
    fig.tight_layout()
    fig.savefig(f"{OUT}/fig_latch.png")
    plt.close(fig)




def fig_pixels():
    """真实截屏的一个 16×16 像素角落 + 网格与比特标注。"""
    from PIL import Image, ImageDraw
    cap = np.asarray(Image.open(f"{OUT}/file_frame_capture.png").convert("L"))
    crop = cap[40:56, 1300:1316]
    S = 26
    pad_l, pad_t = 110, 150
    canvas = Image.new("RGB", (pad_l + 16 * S + 40, pad_t + 16 * S + 90), (15, 17, 22))
    d = ImageDraw.Draw(canvas)
    d.text((pad_l - 95, 26), "真实截屏里的 16×16 像素 = 32 字节", font=font(30), fill=(240, 240, 246))
    d.text((pad_l - 95, 72), "每格 1 bit：白 = 1，黑 = 0", font=font(23), fill=(150, 152, 164))
    d.text((pad_l - 95, 104), "（从帧缓冲逐位读回，未经任何修饰）", font=font(21), fill=(120, 122, 134))
    for y in range(16):
        for x in range(16):
            v = 255 if crop[y, x] > 127 else 20
            canvas.paste(Image.new("RGB", (S - 2, S - 2), (v, v, v)),
                         (pad_l + x * S + 1, pad_t + y * S + 1))
            d.text((pad_l + x * S + 6, pad_t + y * S + 4), "1" if crop[y, x] > 127 else "0",
                   font=font(14), fill=(90, 90, 100) if crop[y, x] > 127 else (170, 170, 180))
    d.rectangle([pad_l, pad_t, pad_l + 16 * S, pad_t + 16 * S], outline=(90, 140, 255), width=3)
    canvas.save(f"{OUT}/fig_pixels.png")


def fig_phone():
    """手机相机通道：真实投影模型（4032×3024，f=3026 px，27" 屏）下的 SER 热图。"""
    d = json.load(open(f"{OUT}/phone.json"))
    sw = d["sweep"]
    dists = sorted({r["dist"] for r in sw}, reverse=True)
    cells = sorted({r["cell"] for r in sw})
    fig, axes = plt.subplots(1, 2, figsize=(12.6, 5.4), dpi=150)
    for ax, bpp in zip(axes, (1, 2)):
        M = np.full((len(dists), len(cells)), np.nan)
        OK = np.zeros_like(M, dtype=bool)
        for r in sw:
            if r["bpp"] != bpp:
                continue
            i, j = dists.index(r["dist"]), cells.index(r["cell"])
            M[i, j] = r["ser"] * 100
            OK[i, j] = r["ok"]
        from matplotlib.colors import LogNorm
        Mm = np.ma.masked_invalid(np.where(M <= 0, 1e-4, M))
        im = ax.imshow(Mm, cmap="magma_r", norm=LogNorm(vmin=1e-4, vmax=100), aspect="auto")
        for i in range(len(dists)):
            for j in range(len(cells)):
                v = M[i, j]
                ax.text(j, i, f"{v:.2f}%\n{'✓ 解码' if OK[i, j] else '× 失败'}",
                        ha="center", va="center", fontsize=8,
                        color="#7dffb0" if OK[i, j] else "#ffb3b3",
                        fontweight="bold" if OK[i, j] else "normal")
        ax.set_xticks(range(len(cells)), [f"{c}px" for c in cells])
        ax.set_yticks(range(len(dists)), [f"{v} mm" for v in dists])
        ax.set_xlabel("格子边长（屏幕像素）")
        if bpp == 1:
            ax.set_ylabel("手机距屏幕距离")
        ax.set_title(f"{bpp} bit/格", fontsize=11.5)
        for sp in ax.spines.values():
            sp.set_visible(False)
    fig.colorbar(im, ax=axes, fraction=0.022, pad=0.03, label="符号错误率 SER %（对数）")
    fig.suptitle("实验四：手机拍照读屏（12.2 MP，f=3026 px，屏幕 597.7×336.2 mm）", fontsize=13, y=1.01)
    fig.savefig(f"{OUT}/fig_phone.png", bbox_inches="tight")
    plt.close(fig)


def fig_phone_pipeline():
    """原帧 → 手机拍到的照片 → 拉正 → 逐格判决。"""
    from PIL import Image, ImageDraw
    import camcodec as cc, manifest as mf
    data = open(f"{OUT}/fig_pixels.png", "rb").read()
    frames, _ = mf.encode_frames(mf.pack("fig_pixels.png", data), cell=4, bpp=1, nsym=32, k=223)
    orig = cc.build_frame(frames[0], 0, len(frames), cell=4, bpp=1)
    H = 380
    def fit(im):
        w = int(im.width * H / im.height)
        return im.resize((w, H), Image.LANCZOS)
    p1 = fit(Image.fromarray(orig))
    p2 = fit(Image.open(f"{OUT}/phone_photo.jpg"))
    warped = Image.open(f"{OUT}/phone_warped.png")
    # 拉正后裁掉外圈留白，只留屏幕
    ww, wh = warped.size
    inner = warped.crop((cc.BORDER_M + cc.BORDER_W - 6, cc.BORDER_M + cc.BORDER_W - 6,
                         ww - cc.BORDER_M - cc.BORDER_W + 6, wh - cc.BORDER_M - cc.BORDER_W + 6))
    p3 = fit(inner.crop((0, 0, min(inner.width, inner.height * 16 // 10), min(inner.height, inner.width * 10 // 16))))
    # 放大一小块像素网格（16×16 格 = 64 px）
    crop = inner.crop((100, 100, 100 + 64, 100 + 64)).resize((H, H), Image.NEAREST)
    p4 = crop
    panels = [(p1, "① 屏幕上的原帧（1080p）"), (p2, "② 手机在 500 mm 处拍到的照片"),
              (p3, "③ 定位四角后拉正"), (p4, "④ 放大：4×4 屏幕像素 = 1 bit")]
    pad, top, cap = 18, 64, 44
    W = sum(p.width for p, _ in panels) + pad * (len(panels) + 1)
    canvas = Image.new("RGB", (W, top + H + cap + 12), (15, 17, 22))
    d = ImageDraw.Draw(canvas)
    d.text((pad, 16), "实验四的数据通路：一只手机把屏幕上的 13 KB 一帧读回来", font=font(27), fill=(240, 240, 246))
    x = pad
    for p, label in panels:
        canvas.paste(p, (x, top))
        d.text((x, top + H + 10), label, font=font(19), fill=(170, 174, 190))
        x += p.width + pad
    canvas.save(f"{OUT}/fig_phone_pipeline.png")


def fig_throughput():
    """屏-相机链路的有效吞吐：实测录像 vs 帧率上限。"""
    d = json.load(open(f"{OUT}/video.json"))
    k_data = 11596
    items = [
        ("录像实测\n（每屏帧停 0.4 s）", d["effective_kbps"]),
        ("30 fps 屏帧\n（RS 后 11.6 KB/帧）", k_data * 30 * 8 / 1000),
        ("60 fps 屏帧\n（RS 后 11.6 KB/帧）", k_data * 60 * 8 / 1000),
    ]
    fig, ax = plt.subplots(figsize=(10, 3.9), dpi=150)
    for i, (name, v) in enumerate(items):
        ax.barh(i, v, color=ACC[i % len(ACC)], height=0.55)
        ax.text(v * 1.12, i, f"{v:,.0f} kbit/s" + ("（≈%.1f KB/s）" % (v / 8)), va="center", fontsize=9.5)
    ax.set_yticks(range(len(items)), [n for n, _ in items])
    ax.set_xscale("log")
    ax.set_xlim(50, 4e4)
    ax.set_xlabel("有效载荷吞吐（kbit/s，对数轴）")
    ax.grid(axis="x", color="#252a33", lw=0.8)
    ax.set_axisbelow(True)
    for s in ("top", "right"):
        ax.spines[s].set_visible(False)
    ax.set_title("屏→手机相机链路（1080p 录像、4 px/格、1 bit/格 + Reed-Solomon）", fontsize=12, pad=12)
    fig.tight_layout()
    fig.savefig(f"{OUT}/fig_throughput.png")
    plt.close(fig)



def fig_apk():
    """APK（Java 编码器）渲染的 2400×1080 原生像素帧 -> 模拟 6.7 寸手机在 200 mm 处拍照。"""
    from PIL import Image, ImageDraw
    import json as _json
    d = _json.load(open(f"{OUT}/apk.json"))
    e2e = [e for e in d["e2e"] if e["cell"] == 8][0]
    H = 420
    a = Image.open(f"{OUT}/apk_frame_2400x1080_c8.png").convert("RGB")
    b = Image.open(f"{OUT}/apk_photo_2400x1080_c8_200mm.jpg").convert("RGB")
    try:                                               # 把照片裁到屏幕附近，方便看清
        import camcodec as _cc
        q = _cc.find_screen_quad(np.asarray(b.convert("L")))
        mx, my = 0.10 * (q[:, 0].max() - q[:, 0].min()), 0.22 * (q[:, 1].max() - q[:, 1].min())
        b = b.crop((int(max(0, q[:, 0].min() - mx)), int(max(0, q[:, 1].min() - my)),
                    int(min(b.width, q[:, 0].max() + mx)), int(min(b.height, q[:, 1].max() + my))))
    except Exception:
        pass
    panels = [(a.resize((int(a.width * H / a.height), H), Image.LANCZOS),
               "① APK 内 Java 编码器渲染的帧：2400×1080 原生像素，268×103 格，8 px/格"),
              (b.resize((int(b.width * H / b.height), H), Image.LANCZOS),
               "② 模拟 6.7 寸手机在 200 mm 处拍到的照片（裁到屏幕附近；原图 4032×3024）")]
    pad, top, cap = 16, 58, 40
    W = sum(p.width for p, _ in panels) + pad * 3
    canvas = Image.new("RGB", (W, top + H + cap + 8), (15, 17, 22))
    dr = ImageDraw.Draw(canvas)
    dr.text((pad, 14), f"实验七：APK 生成的帧 → 手机拍照 → 接收端自动认出 268×103 网格，13 帧全部还原（sha256 一致）", font=font(24), fill=(240, 240, 246))
    x = pad
    for im, label in panels:
        canvas.paste(im, (x, top))
        dr.text((x, top + H + 8), label, font=font(16), fill=(170, 174, 190))
        x += im.width + pad
    canvas.save(f"{OUT}/fig_apk.png")


if __name__ == "__main__":
    fig_capacity()
    fig_density()
    fig_channel()
    fig_latch()
    fig_pixels()
    fig_phone()
    fig_phone_pipeline()
    fig_throughput()
    fig_apk()
    print("figures done:", sorted(os.listdir(OUT)))
