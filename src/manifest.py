"""manifest.py — 多帧传输的清单格式：文件名 + 长度 + sha256 + 数据；以及分帧/RS 封装。"""
import hashlib
import struct

import camcodec as cc

MAGIC = b"SC1\x00"


def pack(name: str, data: bytes) -> bytes:
    nb = name.encode("utf-8")
    return (MAGIC + struct.pack("<H", len(nb)) + nb + struct.pack("<I", len(data))
            + hashlib.sha256(data).digest() + data)


def unpack(blob: bytes):
    if not blob or blob[:4] != MAGIC:
        return None
    nl = struct.unpack("<H", blob[4:6])[0]
    name = blob[6:6 + nl].decode("utf-8", "replace")
    off = 6 + nl
    n = struct.unpack("<I", blob[off:off + 4])[0]
    sha = blob[off + 4:off + 36]
    data = blob[off + 36:off + 36 + n]
    return dict(name=name, size=n, sha_ok=hashlib.sha256(data).digest() == sha,
                got=len(data), data=data)


def encode_frames(payload: bytes, cell=4, bpp=1, nsym=32, k=223):
    """把 payload 切成多帧，每帧做 RS 编码。返回 (frames[bytes], meta)。"""
    cap = cc.frame_capacity(cell, bpp)
    nblocks = cap // (k + nsym)
    k_data = nblocks * k
    frames = []
    for i in range(0, len(payload), k_data):
        chunk = payload[i:i + k_data]
        frames.append(cc.rs_encode(chunk, nsym=nsym, k=k))
    return frames, {"k_data": k_data, "nsym": nsym, "k": k, "cell": cell, "bpp": bpp,
                    "n_frames": len(frames)}


def decode_frames(coded_frames, nsym=32, k=223):
    """coded_frames: {idx: bytes}（含 RS 校验的码字）。返回拼接后的明文。"""
    out = bytearray()
    for idx in sorted(coded_frames):
        dec, _ = cc.rs_decode(coded_frames[idx], nsym=nsym, k=k)
        out += dec
    return bytes(out)