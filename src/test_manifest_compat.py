"""test_manifest_compat.py — SC1/SC2 清单（v1.3 自动 DEFLATE 压缩）的 Java ↔ Python 兼容性与回环测试。

测什么：
  1. Java FrameCodec.packPayload（APK 内同一份代码）打包 → Python manifest.unpack 解开、SHA 校验、与原文件一致；
  2. Python manifest.pack → Java FrameCodec.unpackManifest 解开并一致；
  3. 两边产出的 blob 是否逐字节相同（都用 zlib raw DEFLATE level 9）；
  4. 压缩样本：文本 / JSON / PNG / 全零 / 随机 / 空 / 极小（应走 SC1 或 SC2 自动选择）；
  5. 整条像素帧链路：screenlink.encode（SC2）→ 理想帧 → decode_gray → manifest.unpack（含大文本 1 帧装下）。
结果写 results/compression.json。
"""
import hashlib
import json
import os
import subprocess
import sys

BASE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(BASE, "src"))
import manifest as mf  # noqa: E402
import screenlink as sl  # noqa: E402

JOUT = "/tmp/jt_manifest_compat"
SDK = os.environ.get("ANDROID_SDK", os.path.join(os.path.dirname(BASE), ".android-sdk"))
JDK = os.environ.get("JAVA_HOME", os.path.join(SDK, "jdk-17.0.21.1+2"))


def java(*args):
    r = subprocess.run([os.path.join(JDK, "bin", "java"), "-cp", JOUT, "com.screenchip.app.PackTool"] + list(args),
                       capture_output=True, text=True)
    return r.stdout.strip() + r.stderr.strip()


def main():
    os.makedirs(JOUT, exist_ok=True)
    os.makedirs(os.path.join(JOUT, "t"), exist_ok=True)
    files = ["RS.java", "FrameCodec.java"]
    src = [os.path.join(BASE, "android", "app", "java", "com", "screenchip", "app", f) for f in files]
    src.append(os.path.join(BASE, "android", "tools", "PackTool.java"))
    subprocess.run([os.path.join(JDK, "bin", "javac"), "-encoding", "UTF-8", "-d", JOUT] + src, check=True)

    samples = {
        "note.txt": ("note.txt", ("把屏幕当芯片：这段文字现在存在手机屏幕的像素格子里，由另一台手机的相机读回去。\n" * 300).encode()),
        "big.txt": ("big.txt", "".join("SCREENCHIP compression test line %05d: the quick brown fox jumps over the lazy dog.\n" % i for i in range(4000)).encode()),
        "fig_pixels.png": ("fig_pixels.png", open(os.path.join(BASE, "results", "fig_pixels.png"), "rb").read()),
        "data.json": ("d.json", json.dumps([{"a": i, "b": "x" * 10} for i in range(400)]).encode()),
        "zeros.bin": ("zeros.bin", bytes(200000)),
        "random.bin": ("random.bin", os.urandom(5000)),
        "empty.txt": ("empty.txt", b""),
        "small.txt": ("small.txt", b"hello screenchip"),
    }
    res = {"samples": {}, "frame_roundtrip": []}
    inp, jb, pb, jout = [os.path.join(JOUT, "t", n) for n in ("in", "jblob", "pblob", "jout")]
    for k, (name, data) in samples.items():
        open(inp, "wb").write(data)
        if os.path.exists(jb):
            os.remove(jb)
        line = java("pack", jb, inp, name)
        blob_j = open(jb, "rb").read()
        u = mf.unpack(blob_j)
        j2p = bool(u and u["sha_ok"] and u["data"] == data)
        blob_p = mf.pack(name, data)
        open(pb, "wb").write(blob_p)
        ou = java("unpack", pb, jout)
        p2j = ou.startswith("UNPACK ok") and open(jout, "rb").read() == data
        res["samples"][k] = {"raw": len(data), "blob": len(blob_p), "magic": blob_p[:3].decode("latin1"),
                             "method": u["method"] if u else None,
                             "payload": u["packed"] if u else None,
                             "java_pack_py_unpack": j2p, "py_pack_java_unpack": p2j,
                             "identical_bytes": blob_j == blob_p, "java_line": line}
        print(k, res["samples"][k], flush=True)

    for name, data, W, H, cell in [("fig_pixels.png", samples["fig_pixels.png"][1], 1920, 1080, 4),
                                   ("big.txt", samples["big.txt"][1], 1920, 1080, 4),
                                   ("note.txt", samples["note.txt"][1], 1920, 1080, 4),
                                   ("small.txt", b"hello screenchip", 1920, 1080, 4)]:
        g = sl.geom(W, H, cell)
        frames, meta = sl.encode(name, data, g)
        out = {}
        for i, c in enumerate(frames):
            img = sl.build_frame(c, i, len(frames), g)
            d, info = sl.decode_gray(img)
            if d is None:
                raise RuntimeError("decode failed %s frame %d: %r" % (name, i, info))
            out[info["idx"]] = d
        blob = mf.decode_frames(out)
        u = mf.unpack(blob)
        ok = bool(u and u["sha_ok"] and u["data"] == data)
        row = {"file": name, "raw": len(data), "payload": meta["payload_bytes"], "frames": meta["n_frames"],
               "W": W, "H": H, "cell": cell, "method": u["method"] if u else None, "ok": ok}
        print(row, flush=True)
        res["frame_roundtrip"].append(row)
    with open(os.path.join(BASE, "results", "compression.json"), "w", encoding="utf-8") as f:
        json.dump(res, f, ensure_ascii=False, indent=1)
    print("saved results/compression.json")


if __name__ == "__main__":
    main()
