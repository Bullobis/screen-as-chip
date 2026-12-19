"""manifest.py — 多帧传输的清单格式：文件名 + 长度 + sha256 + （可选 DEFLATE 压缩）数据；以及分帧/RS 封装。

两种清单头（接收端都认）：
  · SC1：`"SC1\\0" + u16 名长 + 名字(UTF-8) + u32 数据长 + sha256(原始数据 32B) + 原始数据`
         —— 未压缩，与 v1.0~v1.2 完全兼容。
  · SC2：`"SC2\\0" + u16 名长 + 名字(UTF-8) + u32 原始数据长 + sha256(原始数据 32B) + u8 方法 + u32 载荷长 + 载荷`
         方法 0 = 原样存储（=SC1 但带新头），1 = raw DEFLATE（RFC 1951，无 zlib 头）。
`pack()` 自动选择：数据能压小（压缩后 + 12 字节仍小于原长）就用 SC2/DEFLATE，否则退回 SC1 原样。
sha256 永远对**原始文件数据**计算，解压后校验。
"""
import hashlib
import struct
import zlib

import camcodec as cc

MAGIC = b"SC1\x00"
MAGIC2 = b"SC2\x00"

METHOD_STORE = 0
METHOD_DEFLATE = 1


def _deflate(data: bytes) -> bytes:
    co = zlib.compressobj(9, zlib.DEFLATED, -15)
    return co.compress(data) + co.flush()


def pack(name: str, data: bytes, force: str = None) -> bytes:
    """打包清单。force=None 自动（有收益才压）；'deflate' 强制压缩；'store' 强制不压（旧 SC1）。"""
    nb = name.encode("utf-8")
    comp = None
    if force != "store" and len(data) > 64:
        try:
            comp = _deflate(data)
        except Exception:
            comp = None
    use = comp is not None and (force == "deflate" or len(comp) + 12 < len(data))
    if use:
        return (MAGIC2 + struct.pack("<H", len(nb)) + nb + struct.pack("<I", len(data))
                + hashlib.sha256(data).digest()
                + struct.pack("<BI", METHOD_DEFLATE, len(comp)) + comp)
    return (MAGIC + struct.pack("<H", len(nb)) + nb + struct.pack("<I", len(data))
            + hashlib.sha256(data).digest() + data)


def unpack(blob: bytes):
    """解析清单 blob -> dict(name, size, sha_ok, got, data[, method, packed])；不是清单返回 None。"""
    if not blob or len(blob) < 4 or blob[:1] != b"S" or blob[1:2] != b"C" or blob[3:4] != b"\x00":
        return None
    ver = blob[2:3]
    if ver not in (b"1", b"2"):
        return None
    nl = struct.unpack("<H", blob[4:6])[0]
    name = blob[6:6 + nl].decode("utf-8", "replace")
    off = 6 + nl
    n = struct.unpack("<I", blob[off:off + 4])[0]
    sha = blob[off + 4:off + 36]
    body = off + 36
    if ver == b"1":
        data = blob[body:body + n]
        return dict(name=name, size=n, sha_ok=hashlib.sha256(data).digest() == sha,
                    got=len(data), data=data, method=METHOD_STORE, packed=len(data))
    # SC2
    if len(blob) < body + 5:
        return None
    method = blob[body]
    plen = struct.unpack("<I", blob[body + 1:body + 5])[0]
    payload = blob[body + 5:body + 5 + plen]
    if method == METHOD_STORE:
        data = payload[:n]
    elif method == METHOD_DEFLATE:
        try:
            data = zlib.decompress(payload, -15)
        except Exception:
            return dict(name=name, size=n, sha_ok=False, got=0, data=b"", method=method, packed=len(payload))
    else:
        return None
    return dict(name=name, size=n, sha_ok=hashlib.sha256(data).digest() == sha,
                got=len(data), data=data, method=method, packed=len(payload))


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