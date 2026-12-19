"""camcodec.py — 给相机读的屏幕帧格式（带白色定位边框 + Reed-Solomon 纠错）。

屏幕上的布局（默认 1920×1080）：
  外层 24px 黑边 | 16px 纯白定位框 | 24px 黑隔断 | 数据格阵列 | ...对称
接收端：找白色定位框外轮廓 -> 四角 -> 透视变换拉回 1920×1080 -> 逐格取中心 -> 局部白/黑参考归一化 -> 量化 -> 比特 -> RS 纠错。
"""
import hashlib
import numpy as np
import zlib
from scipy.ndimage import minimum_filter, maximum_filter

W, H = 1920, 1080
BORDER_M = 24     # 外黑边
BORDER_W = 16     # 白色定位框
GAP = 24          # 白框到数据区
INNER = BORDER_M + BORDER_W + GAP         # 数据区起点 = 64
MAGIC = 0xC0DE
HDR_BITS = 16 + 8 + 8 + 32 + 32            # magic + frame_idx + n_frames + len + crc32


def grid_shape(cell):
    cols = (W - 2 * INNER) // cell
    rows = (H - 2 * INNER) // cell
    return rows, cols


def frame_capacity(cell=4, bpp=1):
    rows, cols = grid_shape(cell)
    return (rows * cols * bpp - HDR_BITS) // 8


def _int_to_bits(v, n):
    return np.array([(v >> (n - 1 - i)) & 1 for i in range(n)], dtype=np.uint8)


def _bits_to_int(b):
    v = 0
    for x in b:
        v = (v << 1) | int(x)
    return v


def bytes_to_bits(data):
    return np.unpackbits(np.frombuffer(data, dtype=np.uint8))


def bits_to_bytes(bits):
    n = bits.size // 8 * 8
    return np.packbits(bits[:n]).tobytes()


def frame_stream(data, frame_idx=0, n_frames=1, cell=4, bpp=1, seed=7):
    """一帧的完整比特流（帧头 + 载荷 + 随机填充），长度 = rows*cols*bpp。"""
    rows, cols = grid_shape(cell)
    cap_bits = rows * cols * bpp
    pbits = bytes_to_bits(data)
    if pbits.size + HDR_BITS > cap_bits:
        raise ValueError(f"数据 {len(data)}B 超过一帧容量 {frame_capacity(cell, bpp)}B")
    hdr = np.concatenate([_int_to_bits(MAGIC, 16), _int_to_bits(frame_idx, 8),
                          _int_to_bits(n_frames, 8),
                          _int_to_bits(pbits.size, 32),
                          _int_to_bits(zlib.crc32(data) & 0xFFFFFFFF, 32)])
    rng = np.random.default_rng(seed + frame_idx)
    stream = np.zeros(cap_bits, dtype=np.uint8)
    stream[: HDR_BITS] = hdr
    stream[HDR_BITS:HDR_BITS + pbits.size] = pbits
    stream[HDR_BITS + pbits.size:] = rng.integers(0, 2, cap_bits - HDR_BITS - pbits.size,
                                                  dtype=np.uint8)
    return stream


def build_frame(data, frame_idx=0, n_frames=1, cell=4, bpp=1, seed=7):
    """编码一帧：data 为字节串（已含 RS 校验），返回 (H,W) uint8 灰度图。"""
    rows, cols = grid_shape(cell)
    levels = 1 << bpp
    stream = frame_stream(data, frame_idx, n_frames, cell, bpp, seed)
    vals = stream.reshape(-1, bpp) @ (1 << np.arange(bpp - 1, -1, -1)) if bpp > 1 else stream
    step = 255 // (levels - 1)
    grid = (vals.astype(np.uint8) * step).reshape(rows, cols)
    big = np.repeat(np.repeat(grid, cell, axis=0), cell, axis=1)

    img = np.zeros((H, W), np.uint8)
    img[INNER:INNER + rows * cell, INNER:INNER + cols * cell] = big
    img[BORDER_M:BORDER_M + BORDER_W, BORDER_M:W - BORDER_M] = 255
    img[H - BORDER_M - BORDER_W:H - BORDER_M, BORDER_M:W - BORDER_M] = 255
    img[BORDER_M:H - BORDER_M, BORDER_M:BORDER_M + BORDER_W] = 255
    img[BORDER_M:H - BORDER_M, W - BORDER_M - BORDER_W:W - BORDER_M] = 255
    return img


def find_screen_quad(gray):
    """在相机照片里找白色定位框外轮廓，返回拉正到屏幕坐标的 4 个角（TL,TR,BR,BL）。"""
    import cv2
    blur = cv2.GaussianBlur(gray, (5, 5), 0)
    _, th = cv2.threshold(blur, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
    cnts, _ = cv2.findContours(th, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    if not cnts:
        return None
    c = max(cnts, key=cv2.contourArea)
    if cv2.contourArea(c) < 0.05 * gray.size:
        return None
    peri = cv2.arcLength(c, True)
    for eps in (0.02, 0.03, 0.05):
        ap = cv2.approxPolyDP(c, eps * peri, True)
        if len(ap) == 4:
            break
    else:
        ap = cv2.boxPoints(cv2.minAreaRect(c)).astype(np.int32).reshape(-1, 1, 2)
    pts = ap.reshape(-1, 2).astype(np.float32)
    s = pts.sum(axis=1)
    d = np.diff(pts, axis=1).ravel()
    quad = np.array([pts[np.argmin(s)], pts[np.argmin(d)],
                     pts[np.argmax(s)], pts[np.argmax(d)]], dtype=np.float32)
    return refine_quad(c.reshape(-1, 2).astype(np.float32), quad)


def _line_fit(points):
    """最小二乘直线：返回 (点, 方向)。"""
    mean = points.mean(axis=0)
    u, s_, vt = np.linalg.svd(points - mean)
    return mean, vt[0]


def _intersect(l1, l2):
    (p1, v1), (p2, v2) = l1, l2
    A = np.array([[v1[0], -v2[0]], [v1[1], -v2[1]]])
    b = p2 - p1
    t = np.linalg.solve(A, b)
    return p1 + t[0] * v1


def refine_quad(contour, quad):
    """亚像素四角：把轮廓点按边分组，各边做直线拟合，再求相邻边交点。"""
    pts = contour.astype(np.float64)
    lines = []
    for i in range(4):
        a, b = quad[i].astype(np.float64), quad[(i + 1) % 4].astype(np.float64)
        ab = b - a
        L = np.linalg.norm(ab)
        if L < 1:
            return quad
        u = ab / L
        rel = pts - a
        t = rel @ u
        n = np.abs(rel[:, 0] * u[1] - rel[:, 1] * u[0])
        sel = (t > 0.08 * L) & (t < 0.92 * L) & (n < max(2.5, 0.004 * L))
        if sel.sum() < 8:
            return quad
        lines.append(_line_fit(pts[sel]))
    return np.array([_intersect(lines[i - 1], lines[i]) for i in range(4)], dtype=np.float32)


def warp_to_screen(photo_gray, quad):
    """把照片里的屏幕区域透视拉正到 1920×1080 的屏幕坐标系。"""
    import cv2
    src = np.array([[BORDER_M, BORDER_M], [W - BORDER_M, BORDER_M],
                    [W - BORDER_M, H - BORDER_M], [BORDER_M, H - BORDER_M]], dtype=np.float32)
    M = cv2.getPerspectiveTransform(quad.astype(np.float32), src)
    return cv2.warpPerspective(photo_gray, M, (W, H), flags=cv2.INTER_LINEAR)


def sample_grid(warped, cell, bpp):
    """逐格采样并做局部白/黑归一化，返回量化后的电平序号图 (rows, cols)。"""
    rows, cols = grid_shape(cell)
    core = warped[INNER:INNER + rows * cell, INNER:INNER + cols * cell].astype(np.float32)
    c0, c1 = cell // 4, cell - cell // 4
    g = core.reshape(rows, cell, cols, cell)[:, c0:c1, :, c0:c1].mean(axis=(1, 3))
    # 局部白参考 / 黑参考：窗口 ~ 21 格，足够覆盖多电平数据
    hi = maximum_filter(g, size=21)
    lo = minimum_filter(g, size=21)
    norm = (g - lo) / np.maximum(hi - lo, 1e-6)
    levels = 1 << bpp
    q = np.clip(np.rint(norm * (levels - 1)), 0, levels - 1).astype(np.uint8)
    return q, g, norm


def decode_warped(warped, cell=4, bpp=1):
    """从拉正后的屏幕图解码一帧，返回 (payload, info)。"""
    q, g, norm = sample_grid(warped, cell, bpp)
    bits = np.unpackbits(q.ravel()[:, None], axis=1)[:, -bpp:].ravel() if bpp > 1 else q.ravel()
    if bits.size < HDR_BITS or _bits_to_int(bits[:16]) != MAGIC:
        return None, {"ok": False, "reason": "magic"}
    idx = _bits_to_int(bits[16:24])
    n = _bits_to_int(bits[24:32])
    ln = _bits_to_int(bits[32:64])                 # 载荷比特数
    crc = _bits_to_int(bits[64:96])
    if ln <= 0 or HDR_BITS + ln > bits.size:
        return None, {"ok": False, "reason": f"len {ln}"}
    data = bits_to_bytes(bits[HDR_BITS:HDR_BITS + ln])
    ok = (zlib.crc32(data) & 0xFFFFFFFF) == crc
    return data, {"ok": ok, "idx": idx, "n": n, "len": ln}


# ---------------- Reed-Solomon over GF(256) ----------------
def rs_encode(data, nsym=32, k=223):
    """分块 RS 编码。每块 k 字节数据 -> k+nsym 码字。返回总字节串（可被一帧装下）。"""
    import reedsolo
    rsc = reedsolo.RSCodec(nsym)
    out = bytearray()
    for i in range(0, len(data), k):
        blk = data[i:i + k].ljust(k, b"\x00")
        out += bytes(rsc.encode(blk))
    return bytes(out)


def rs_decode(coded, nsym=32, k=223):
    """分块 RS 解码，返回 (data, stats)。"""
    import reedsolo
    rsc = reedsolo.RSCodec(nsym)
    out = bytearray()
    nerr = 0
    nblocks = 0
    for i in range(0, len(coded), k + nsym):
        blk = coded[i:i + k + nsym]
        if len(blk) < k + nsym:
            blk = blk.ljust(k + nsym, b"\x00")
        nblocks += 1
        try:
            msg, _, err = rsc.decode(blk)
            nerr += len(err)
            out += bytes(msg)
        except reedsolo.ReedSolomonError:
            out += bytes(blk[:k])       # 纠不动就原样交出，靠外层 CRC 发现
    return bytes(out), {"blocks": nblocks, "corrected_bytes": nerr}


def payload_bits(q, bpp=1):
    """把量化后的电平网格转回载荷比特流（跳过 96 位帧头）。"""
    v = q.ravel()
    bits = np.unpackbits(v[:, None], axis=1)[:, -bpp:].ravel() if bpp > 1 else v
    return bits[HDR_BITS:]


def sha16(b):
    return hashlib.sha256(bytes(b)).hexdigest()[:16]