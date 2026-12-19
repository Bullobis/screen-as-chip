"""screenlink.py — 协议 v2：几何自适应的屏幕帧（跟着屏幕原生分辨率走）+ 接收端“盲同步”。

为什么要 v2：v1 的帧固定 1920×1080、4 px/格。手机上把 1920×1080 的原图缩放到 1080×2400
会被重采样，格子边缘发糊；而且浪费了屏幕多出来的像素。v2 直接按屏幕原生像素排网格：

    cols = W // cell - 32      rows = H // cell - 32
    外黑边 6*cell | 白框 4*cell | 黑隔断 6*cell | 数据格（cell×cell 屏幕像素 = 1 bit）| 对称

所以 1920×1080 + cell=4 时它恰好退化成 v1 的布局（448×238 格）。接收端不需要事先知道
分辨率：把白框透视拉正后，在“不知道列数”的情况下枚举列数做盲同步——对每个候选列数
cols 算出节距 p = NW/(20+cols)，在第 0 行采 128 位帧头，谁的头能对上 magic+tag+校验，
谁就是真正的 cols。帧头里再带 rows，网格几何就完全自描述了。

帧头 128 bit（MSB first）：magic(16)=0xC0DE, idx(8), n_frames(8), payload_bits(32),
crc32(32), cols(12), rows(12), tag(8)=0xA2；随后是载荷比特（分块 RS(255,223) 码字），
再后面是随机填充到 rows*cols 位。
"""
import hashlib
import struct
import zlib

import numpy as np
import cv2
from scipy.ndimage import minimum_filter, maximum_filter

import camcodec as cc
import manifest as mf

MAGIC = 0xC0DE
TAG = 0xA2
HDR_BITS = 128
U_MARGIN, U_BORDER, U_GAP = 6, 4, 6           # 以“格”为单位
U_INNER = U_MARGIN + U_BORDER + U_GAP         # 16 格：帧边 -> 数据区
U_BOX = 2 * U_BORDER + 2 * U_GAP              # 20 格：白框外沿 -> 白框外沿（含 cols 格数据）
NW = 2400                                      # 接收端拉正后的基准宽度（像素）
# 盲同步用的拉正宽度分级：第一级够 4~12 px 格；格子小（1~2 px）时需要把画布拉高，保证每格 ≥ 3 个拉正像素
NW_TIERS = (2400, 7200, 10400)


# ---------------------------------------------------------------- 几何
def geom(W, H, cell, nsym=32, k=223):
    """由屏幕像素尺寸 W×H 和格子边长 cell（屏幕像素）推出整套几何参数。"""
    W, H, cell = int(W), int(H), int(cell)
    cols = W // cell - 32
    rows = H // cell - 32
    if cols < 128 or rows < 32:
        raise ValueError(f"屏幕 {W}x{H} 放不下：cols={cols}, rows={rows}")
    usedW, usedH = (cols + 32) * cell, (rows + 32) * cell
    cap_bits = rows * cols
    cap_bytes = (cap_bits - HDR_BITS) // 8
    n_blocks = cap_bytes // (k + nsym)
    return dict(W=W, H=H, cell=cell, cols=cols, rows=rows,
                usedW=usedW, usedH=usedH, xOff=(W - usedW) // 2, yOff=(H - usedH) // 2,
                cap_bits=cap_bits, cap_bytes=cap_bytes, n_blocks=n_blocks,
                k_data=n_blocks * k, nsym=nsym, k=k)


def _int_bits(v, n):
    return np.array([(v >> (n - 1 - i)) & 1 for i in range(n)], dtype=np.uint8)


def frame_bits(coded, idx, n_frames, g, seed=7):
    """一帧的完整比特流（rows*cols 个 0/1，行优先）。"""
    rows, cols = g["rows"], g["cols"]
    cap = rows * cols
    pbits = len(coded) * 8
    hdr = np.concatenate([_int_bits(MAGIC, 16), _int_bits(idx & 0xFF, 8), _int_bits(n_frames & 0xFF, 8),
                          _int_bits(pbits, 32), _int_bits(zlib.crc32(coded) & 0xFFFFFFFF, 32),
                          _int_bits(cols, 12), _int_bits(rows, 12), _int_bits(TAG, 8)])
    assert hdr.size == HDR_BITS
    if HDR_BITS + pbits > cap:
        raise ValueError("码字超过一帧容量")
    pb = np.unpackbits(np.frombuffer(coded, dtype=np.uint8))
    out = np.zeros(cap, dtype=np.uint8)
    out[:HDR_BITS] = hdr
    out[HDR_BITS:HDR_BITS + pbits] = pb
    rng = np.random.default_rng(seed + idx)
    out[HDR_BITS + pbits:] = rng.integers(0, 2, cap - HDR_BITS - pbits, dtype=np.uint8)
    return out


def build_frame(coded, idx, n_frames, g, seed=7):
    """画一帧：返回 (H, W) uint8（0 / 255）。"""
    W, H, cell = g["W"], g["H"], g["cell"]
    rows, cols, xo, yo = g["rows"], g["cols"], g["xOff"], g["yOff"]
    bits = frame_bits(coded, idx, n_frames, g, seed).reshape(rows, cols)
    img = np.zeros((H, W), np.uint8)
    block = np.repeat(np.repeat(bits * 255, cell, axis=0), cell, axis=1)
    x0, y0 = xo + U_INNER * cell, yo + U_INNER * cell
    img[y0:y0 + rows * cell, x0:x0 + cols * cell] = block.astype(np.uint8)
    # 白色定位框（白框外沿矩形向内 4 格厚）
    bx0, by0 = xo + U_MARGIN * cell, yo + U_MARGIN * cell
    bx1, by1 = xo + g["usedW"] - U_MARGIN * cell, yo + g["usedH"] - U_MARGIN * cell
    bw = U_BORDER * cell
    img[by0:by0 + bw, bx0:bx1] = 255
    img[by1 - bw:by1, bx0:bx1] = 255
    img[by0:by1, bx0:bx0 + bw] = 255
    img[by0:by1, bx1 - bw:bx1] = 255
    return img


def encode(name, data, g):
    """与 manifest.encode_frames 同逻辑，但按 g 的容量分帧。返回 (frames: [coded bytes], meta)。"""
    payload = mf.pack(name, data)
    kd = g["k_data"]
    frames = [cc.rs_encode(payload[i:i + kd], nsym=g["nsym"], k=g["k"]) for i in range(0, len(payload), kd)]
    return frames, dict(n_frames=len(frames), payload_bytes=len(payload), k_data=kd,
                        cols=g["cols"], rows=g["rows"], cell=g["cell"], W=g["W"], H=g["H"])


# ---------------------------------------------------------------- 接收端
def _quad_box(quad):
    """白框外沿四角 -> (宽, 高) 的平均像素长度（用于设定拉正后画布的高）。"""
    q = quad.astype(np.float64)
    top, bottom = np.linalg.norm(q[1] - q[0]), np.linalg.norm(q[2] - q[3])
    left, right = np.linalg.norm(q[3] - q[0]), np.linalg.norm(q[2] - q[1])
    return (top + bottom) / 2, (left + right) / 2


def expand_quad(q, d=0.5):
    """轮廓点落在边界像素的中心（比白框真实外边界内缩 0.5 px）；把四条边沿法线外扩 d 像素再求交点。"""
    q = np.asarray(q, dtype=np.float64).reshape(4, 2)
    c = q.mean(axis=0)
    lines = []
    for i in range(4):
        a, b = q[i], q[(i + 1) % 4]
        e = b - a
        n = np.array([e[1], -e[0]], dtype=np.float64)
        n /= np.linalg.norm(n)
        if np.dot(n, (a + b) / 2 - c) < 0:
            n = -n
        lines.append((a + n * d, e))
    out = []
    for i in range(4):
        p1, e1 = lines[(i - 1) % 4]
        p2, e2 = lines[i]
        A = np.array([e1, -e2]).T
        t = np.linalg.solve(A, p2 - p1)
        out.append(p1 + e1 * t[0])
    return np.array(out, dtype=np.float32)


def refine_quad_subpix(gray, quad, n=200, rng=2.5, step=0.25):
    """亚像素四角：沿每条边取强度剖面，找白->黑 50% 过零点（局部 hi/lo 归一），再直线拟合求交点。

    返回的四边形就是白框的真实外边界（不再需要 expand_quad）。用于 1~2 px 小格时把角点误差压到 ~0.1 px。
    """
    q = np.asarray(quad, dtype=np.float64).reshape(4, 2)
    img = gray.astype(np.float32)
    offs = np.arange(-rng, rng + 1e-6, step)
    K = len(offs)
    lines = []
    for i in range(4):
        a, b = q[i], q[(i + 1) % 4]
        e = b - a
        L = float(np.linalg.norm(e))
        if L < 20:
            return q.astype(np.float32)
        u = e / L
        nr = np.array([-u[1], u[0]])
        ts = np.linspace(0.06, 0.94, n) * L
        pts = a[None, :] + ts[:, None] * u[None, :]
        sx = (pts[:, 0:1] + offs[None, :] * nr[0]).astype(np.float32)
        sy = (pts[:, 1:2] + offs[None, :] * nr[1]).astype(np.float32)
        v = cv2.remap(img, sx, sy, cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE).astype(np.float64)
        hi = v.max(axis=1, keepdims=True)
        lo = v.min(axis=1, keepdims=True)
        ok = (hi - lo)[:, 0] > 40
        thr = (hi + lo) / 2.0
        d = v - thr
        good, epos = [], []
        for k in range(n):
            if not ok[k]:
                continue
            sign = d[k] > 0
            idx = np.where(sign[1:] != sign[:-1])[0]
            if idx.size == 0:
                continue
            # 选离边中心(offset=0)最近的那个过零点
            cand = idx + (d[k, idx] / (d[k, idx] - d[k, idx + 1]))
            offs_c = offs[0] + cand * step
            j = int(np.argmin(np.abs(offs_c)))
            off = float(offs_c[j])
            if abs(off) > rng - step:
                continue
            good.append(k)
            epos.append(off)
        if len(good) < 20:
            return q.astype(np.float32)
        p3 = pts[good] + np.array(epos)[:, None] * nr[None, :]
        mean = p3.mean(axis=0)
        _, _, vt = np.linalg.svd(p3 - mean)
        lines.append((mean, vt[0]))
    return np.array([_isect(lines[i - 1], lines[i]) for i in range(4)], dtype=np.float32)


def _isect(l1, l2):
    (p1, v1), (p2, v2) = l1, l2
    A = np.array([[v1[0], -v2[0]], [v1[1], -v2[1]]])
    t = np.linalg.solve(A, p2 - p1)
    return p1 + t[0] * v1


def warp_box(gray, quad, nw=NW, expand=0.5):
    """把白框外边界 quad 拉正为宽 nw 的矩形（高按 quad 自身长宽比）。返回灰度 uint8 图。

    expand=0.5：quad 来自轮廓点（位于边界像素中心，需外扩半像素）；quad 已由 refine_quad_subpix
    给出真实边界时传 expand=0。
    """
    q = expand_quad(quad, expand) if expand else np.asarray(quad, dtype=np.float32).reshape(4, 2)
    bw = 0.5 * (np.linalg.norm(q[2] - q[3]) + np.linalg.norm(q[1] - q[0]))
    bh = 0.5 * (np.linalg.norm(q[3] - q[0]) + np.linalg.norm(q[2] - q[1]))
    nh = int(round(nw * bh / bw))
    h2, w2 = nh, nw
    dst = np.array([[0, 0], [w2, 0], [w2, h2], [0, h2]], dtype=np.float32)
    m = cv2.getPerspectiveTransform(q.astype(np.float32), dst)
    return cv2.warpPerspective(gray, m, (w2, h2), flags=cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE)


def blind_sync(warped, col_min=64, col_max=None):
    """不知道列数时找出网格几何：枚举 cols -> p = NW/(20+cols) -> 采第 0 行 128 位帧头 -> 验证。"""
    nh, nw = warped.shape[:2]
    if col_max is None:
        col_max = nw // 3
    i = (np.arange(HDR_BITS, dtype=np.float32) + 10.5).reshape(1, -1)   # 格子中心（quad 已外扩到白框外边界）
    ones = np.ones((1, HDR_BITS), dtype=np.float32)
    for cols in range(col_min, col_max + 1):
        p = nw / (cols + U_BOX)
        mx = (i * p).astype(np.float32)
        my = np.full((1, HDR_BITS), 10.5 * p, dtype=np.float32)
        v = cv2.remap(warped, mx, my, cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE).ravel().astype(np.float32)
        lo, hi = float(v.min()), float(v.max())
        if hi - lo < 40:                       # 对比度太低，不可能是帧头
            continue
        bits = (v > (lo + hi) / 2).astype(np.uint8)
        b2i = lambda b: int("".join(map(str, b.tolist())), 2)
        if b2i(bits[0:16]) != MAGIC or b2i(bits[120:128]) != TAG:
            continue
        idx = b2i(bits[16:24])
        n = b2i(bits[24:32])
        ln = b2i(bits[32:64])
        crc = b2i(bits[64:96])
        cols_h = b2i(bits[96:108])
        rows_h = b2i(bits[108:120])
        if cols_h != cols or not (32 <= rows_h <= 4095) or not (1 <= n <= 64) or idx >= n:
            continue
        if ln <= 0 or HDR_BITS + ln > rows_h * cols:
            continue
        return dict(cols=cols, rows=rows_h, idx=idx, n=n, len=ln, crc=crc,
                    contrast=hi - lo, p=nw / (cols + U_BOX))
    return None


def sample_grid(warped, cols, rows):
    """按几何逐格采样（3×3 点均值）-> 局部白/黑归一化 -> 0/1 网格。"""
    nh, nw = warped.shape[:2]
    px, py = nw / (cols + U_BOX), nh / (rows + U_BOX)
    cx = (10.0 + np.arange(cols, dtype=np.float32) + 0.5) * px
    cy = (10.0 + np.arange(rows, dtype=np.float32) + 0.5) * py
    g = np.zeros((rows, cols), dtype=np.float32)
    for dx in (-0.22, 0.0, 0.22):
        mx = np.tile((cx + dx * px).astype(np.float32), (rows, 1))
        for dy in (-0.22, 0.0, 0.22):
            my = np.tile((cy + dy * py).astype(np.float32)[:, None], (1, cols))
            g += cv2.remap(warped, mx, my, cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE)
    g /= 9.0
    hi = maximum_filter(g, size=21)
    lo = minimum_filter(g, size=21)
    norm = (g - lo) / np.maximum(hi - lo, 1e-6)
    return (norm > 0.5).astype(np.uint8), g


def decode_warped(warped):
    """从拉正的白框画布解出一帧。返回 (coded_bytes_or_None, info)。"""
    h = blind_sync(warped)
    if h is None:
        return None, {"ok": False, "reason": "no sync（没能对上网格几何）"}
    cols, rows = h["cols"], h["rows"]
    q, _ = sample_grid(warped, cols, rows)
    bits = q.ravel()
    ln = h["len"]
    data = np.packbits(bits[HDR_BITS:HDR_BITS + ln]).tobytes()
    ok = (zlib.crc32(data) & 0xFFFFFFFF) == h["crc"]
    info = {"ok": bool(ok), "idx": h["idx"], "n": h["n"], "len": ln,
            "cols": cols, "rows": rows, "contrast": h["contrast"]}
    return data, info


def decode_gray(gray):
    """从一张照片（灰度）解出一帧：找白框 -> 拉正（分级分辨率，格子越小拉得越宽）-> 盲同步 -> 采样 -> CRC。"""
    quad = cc.find_screen_quad(gray)
    if quad is None:
        return None, {"ok": False, "reason": "no quad"}
    quad_sub = refine_quad_subpix(gray, quad)
    info = {"ok": False, "reason": "no sync"}
    for nw in NW_TIERS:
        warped = warp_box(gray, quad_sub, nw, expand=0.0)
        if warped.shape[1] < 3 * (64 + U_BOX):
            continue
        data, info = decode_warped(warped)
        if data is not None:
            info = dict(info)
            info["nw"] = nw
            return data, info
    return None, info


def decode_photo_file(path):
    img = cv2.imread(path, cv2.IMREAD_GRAYSCALE)
    if img is None:
        return None, {"ok": False, "reason": "unreadable"}
    return decode_gray(img)