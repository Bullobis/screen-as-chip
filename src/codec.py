"""codec.py — 屏幕帧格式：把字节流写成像素电平，再从像素电平读回字节流。

帧格式（每屏幕一帧）：
  [同步行][16b magic][32b 载荷比特数][32b CRC32][载荷][随机填充]
同步行用 0/满量程交替块，用于定位灰度标尺；解码端按已知几何直接采样。
"""
import numpy as np
import zlib

MAGIC = 0xA5C3
HDR_BITS = 16 + 32 + 32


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


def fit(W, H, levels=2, margin=8):
    """一屏能装多少比特（含帧头与边距）。"""
    bpp = int(round(np.log2(levels)))
    cells = (W - 2 * margin) * (H - 2 * margin)  # 以像素为格
    return max(0, cells * bpp - HDR_BITS)


def encode(payload, W=1920, H=1080, levels=2, margin=8, seed=0):
    """载荷 -> (H,W) uint8 电平图。电平 0..levels-1 映射到 0..255。"""
    bpp = int(round(np.log2(levels)))
    cap = fit(W, H, levels, margin)
    pbits = bytes_to_bits(payload)
    if pbits.size > cap:
        raise ValueError(f"载荷 {pbits.size} bit 超过一屏容量 {cap} bit")
    hdr = np.concatenate([_int_to_bits(MAGIC, 16),
                          _int_to_bits(pbits.size, 32),
                          _int_to_bits(zlib.crc32(payload) & 0xFFFFFFFF, 32)])
    total = cap + HDR_BITS
    body = np.zeros(total, dtype=np.uint8)
    stream = np.concatenate([hdr, pbits])
    body[: stream.size] = stream
    rng = np.random.default_rng(seed)
    body[stream.size:] = rng.integers(0, 2, total - stream.size, dtype=np.uint8)

    # 比特流 -> 电平序号
    vals = body.reshape(-1, bpp) @ (1 << np.arange(bpp - 1, -1, -1, dtype=np.uint8)) if bpp else body
    step = 255 // (levels - 1)
    gy = int(np.ceil(vals.size / (W - 2 * margin)))
    grid = np.zeros(gy * (W - 2 * margin), dtype=np.uint8)
    grid[: vals.size] = vals.astype(np.uint8) * step
    grid = grid.reshape(gy, W - 2 * margin)

    img = np.zeros((H, W), dtype=np.uint8)
    hh = min(H - 2 * margin, gy)
    img[margin:margin + hh, margin:margin + (W - 2 * margin)] = grid[:hh]
    # 同步行：画在边距带里（数据区之外），满量程 ↔ 0 的 8px 块，当灰度标尺
    for k in range(margin, W - margin - 8, 16):
        img[2:margin - 2, k:k + 8] = 255
    return img


def decode(img, levels=2, margin=8, expect_bits=None):
    """电平图 -> (payload, info)。噪声/错位由调用方先做几何复原。"""
    bpp = int(round(np.log2(levels)))
    H, W = img.shape
    step = 255 // (levels - 1)
    core = img[margin:margin + max(2, H - 2 * margin), margin:margin + (W - 2 * margin)]
    q = np.clip(np.rint(core.astype(np.int32) / step), 0, levels - 1).astype(np.uint8)
    vals = q.ravel()
    if bpp:
        bits = ((vals[:, None] >> np.arange(bpp - 1, -1, -1)) & 1).astype(np.uint8).ravel()
    else:
        bits = vals
    if bits.size < HDR_BITS:
        raise ValueError("帧太小")
    if _bits_to_int(bits[:16]) != MAGIC:
        return None, {"ok": False, "reason": "magic mismatch"}
    nbits = _bits_to_int(bits[16:48])
    crc = _bits_to_int(bits[48:80])
    if nbits <= 0 or nbits > bits.size - HDR_BITS:
        return None, {"ok": False, "reason": f"bad length {nbits}"}
    payload = bits_to_bytes(bits[HDR_BITS:HDR_BITS + nbits])
    ok = (zlib.crc32(payload) & 0xFFFFFFFF) == crc
    return payload, {"ok": ok, "nbits": nbits, "levels": levels,
                     "bits_per_px": bpp, "payload_bytes": len(payload)}