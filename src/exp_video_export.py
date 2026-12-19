"""exp_video_export.py — 「导出视频 / 导入视频解析」的桌面实测（对应 App v1.2 的 VideoIo）。

流程（与 App 内 VideoIo.exportMp4 / importVideo 同一套几何与解码器）：
  1. Java EncodeTool（APK 内同一份 FrameCodec）按 1920×1080、cell=4/2/1 生成帧 PGM；
  2. ffmpeg libx264 编成 H.264 MP4（yuv420p，10 fps，每帧重复 3 次 = 停留 300 ms，GOP=1 s，不同码率）；
  3. 解析视频：
     a) phone_receiver.py（cv2 逐帧读取 + 盲同步 + RS）端到端还原文件，比对 SHA-256；
     b) 模拟 App 的 importVideo：逐帧读取 → 指纹去重（跳过和上一张完全相同的帧）→ CamDecoder（DecodeTool photos）。
结果写 results/video_export.json。
"""
import hashlib
import json
import os
import shutil
import subprocess
import sys

import cv2
import numpy as np

BASE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(BASE, "src"))
import phone_receiver as pr  # noqa: E402

SRC_FILE = os.path.join(BASE, "results", "fig_pixels.png")
WORK = os.path.join(BASE, "android", "build", "exp_video")
SDK = os.environ.get("ANDROID_SDK", os.path.join(os.path.dirname(BASE), ".android-sdk"))
JDK = os.environ.get("JAVA_HOME", os.path.join(SDK, "jdk-17.0.21.1+2"))
JTOOL = "/tmp/jt_expvideo"

W, H = 1920, 1080
FPS = 10
REPEAT = 3


def sh(cmd, **kw):
    r = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, **kw)
    if r.returncode != 0:
        raise RuntimeError("cmd failed: " + " ".join(cmd) + "\n" + r.stdout[-2000:])
    return r.stdout


def compile_tools():
    os.makedirs(JTOOL, exist_ok=True)
    src = ["RS.java", "FrameCodec.java", "CamDecoder.java"]
    files = [os.path.join(BASE, "android", "app", "java", "com", "screenchip", "app", f) for f in src]
    files += [os.path.join(BASE, "android", "tools", "EncodeTool.java"),
              os.path.join(BASE, "android", "tools", "DecodeTool.java")]
    sh([os.path.join(JDK, "bin", "javac"), "-encoding", "UTF-8", "-d", JTOOL] + files)


def gen_frames(cell):
    outdir = os.path.join(WORK, "c%d" % cell)
    shutil.rmtree(outdir, ignore_errors=True)
    sh([os.path.join(JDK, "bin", "java"), "-cp", JTOOL, "com.screenchip.app.EncodeTool",
        "encode", "fig_pixels.png", SRC_FILE, outdir, str(W), str(H), str(cell)])
    info = dict(l.strip().split("=", 1) for l in open(os.path.join(outdir, "info.txt"), encoding="utf-8") if "=" in l)
    return outdir, info


def make_mp4(frame_dir, n, out_mp4, bitrate, cell):
    """把 n 张 PGM 每张重复 REPEAT 次，按 FPS 编成 H.264 MP4（yuv420p）。"""
    seq = os.path.join(frame_dir, "seq")
    shutil.rmtree(seq, ignore_errors=True)
    os.makedirs(seq)
    k = 0
    for i in range(n):
        src = os.path.join(frame_dir, "frame_%d.pgm" % i)
        for _ in range(REPEAT):
            shutil.copyfile(src, os.path.join(seq, "s_%04d.pgm" % k))
            k += 1
    sh(["ffmpeg", "-y", "-loglevel", "error", "-framerate", str(FPS), "-i", os.path.join(seq, "s_%04d.pgm"),
        "-c:v", "libx264", "-pix_fmt", "yuv420p", "-preset", "veryfast", "-profile:v", "high",
        "-b:v", bitrate, "-maxrate", bitrate, "-bufsize", bitrate, "-g", str(FPS),
        "-x264-params", "keyint=%d:min-keyint=%d:scenecut=0" % (FPS, FPS), out_mp4])
    return os.path.getsize(out_mp4)


def parse_via_receiver(mp4, outdir):
    """a) 桌面接收端 phone_receiver（cv2 逐帧读 + v2 盲同步 + RS）。"""
    shutil.rmtree(outdir, ignore_errors=True)
    os.makedirs(outdir)
    r = subprocess.run([sys.executable, os.path.join(BASE, "src", "phone_receiver.py"), mp4, "-o", outdir],
                       stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    out = r.stdout.strip().splitlines()
    ok = r.returncode == 0 and os.path.exists(os.path.join(outdir, "fig_pixels.png"))
    same = ok and hashlib.sha256(open(os.path.join(outdir, "fig_pixels.png"), "rb").read()).hexdigest() == \
        hashlib.sha256(open(SRC_FILE, "rb").read()).hexdigest()
    return {"rc": r.returncode, "ok": bool(ok and same), "log": out[-2:] if out else []}


def parse_like_app(mp4, workdir):
    """b) 模拟 App importVideo：逐帧读 → 整帧指纹去重 → CamDecoder（DecodeTool photos）拼装。"""
    shutil.rmtree(workdir, ignore_errors=True)
    os.makedirs(workdir)
    cap = cv2.VideoCapture(mp4)
    last, kept, total = None, [], 0
    while True:
        ok, bgr = cap.read()
        if not ok:
            break
        total += 1
        g = cv2.cvtColor(bgr, cv2.COLOR_BGR2GRAY)
        h = hashlib.blake2b(g.tobytes(), digest_size=8).hexdigest()
        if h == last:                        # 和上一张取样完全相同：屏幕没换帧，跳过
            continue
        last = h
        p = os.path.join(workdir, "f_%03d.pgm" % len(kept))
        cv2.imwrite(p, g)
        kept.append(p)
    cap.release()
    r = subprocess.run([os.path.join(JDK, "bin", "java"), "-cp", JTOOL, "com.screenchip.app.DecodeTool",
                        "photos", SRC_FILE] + kept, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    out = r.stdout.strip().splitlines()
    good = any("eq_original=true" in l for l in out)
    return {"video_frames": total, "sampled_distinct": len(kept), "ok": good, "log": out[-6:]}


def main():
    compile_tools()
    # 读取原图尺寸/内容大小
    data = open(SRC_FILE, "rb").read()
    res = {"src": {"name": "fig_pixels.png", "bytes": len(data), "sha256_16": hashlib.sha256(data).hexdigest()[:16]},
           "video": {"W": W, "H": H, "fps": FPS, "repeat_per_frame": REPEAT, "codec": "H.264 (libx264, yuv420p, GOP=1s)"},
           "cases": []}
    plans = [(4, "8M"), (4, "3M"), (4, "20M"), (2, "20M"), (2, "8M"), (1, "20M"), (1, "8M")]
    for cell, br in plans:
        try:
            fdir, info = gen_frames(cell)
            n = int(info["nFrames"])
            mp4 = os.path.join(WORK, "c%d_%s.mp4" % (cell, br))
            sz = make_mp4(fdir, n, mp4, br, cell)
            rec = parse_via_receiver(mp4, os.path.join(WORK, "recv_c%d_%s" % (cell, br)))
            app = parse_like_app(mp4, os.path.join(WORK, "app_c%d_%s" % (cell, br)))
            row = {"cell": cell, "bitrate": br, "frames": n, "kData": int(info["kData"]), "cols": int(info["cols"]),
                   "rows": int(info["rows"]), "mp4_bytes": sz,
                   "receiver_ok": rec["ok"], "app_import_ok": app["ok"],
                   "video_frames": app["video_frames"], "sampled_distinct": app["sampled_distinct"],
                   "receiver_log": rec["log"], "app_log": app["log"]}
            print(json.dumps({k: row[k] for k in ("cell", "bitrate", "frames", "mp4_bytes", "receiver_ok", "app_import_ok",
                                                    "video_frames", "sampled_distinct")}, ensure_ascii=False), flush=True)
            res["cases"].append(row)
        except Exception as e:  # noqa: BLE001
            print("ERR", cell, br, e, flush=True)
            res["cases"].append({"cell": cell, "bitrate": br, "error": str(e)[:400]})
    os.makedirs(os.path.join(BASE, "results"), exist_ok=True)
    with open(os.path.join(BASE, "results", "video_export.json"), "w", encoding="utf-8") as f:
        json.dump(res, f, ensure_ascii=False, indent=1)
    print("saved results/video_export.json")


if __name__ == "__main__":
    main()