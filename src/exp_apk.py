"""exp_apk.py — 验证 APK 里的编码器（Java FrameCodec）在“手机拍手机”场景下能否被接收端读回。

流程：调用 android/build/toolclasses 里的 EncodeTool（与 APK 内同一份 RS/FrameCodec 代码）
      -> 得到每帧 PGM（屏幕原生像素 1:1 画面）
      -> phonecam 模拟另一台手机在 N 厘米外拍照（屏幕按真实手机尺寸给 mm）
      -> phone_receiver.decode_any（v2 盲同步，自动识别 cols/rows）
结果写 results/apk.json，并保存一张样张。
"""
import json
import os
import subprocess
import sys
import time

import numpy as np
import cv2

sys.path.insert(0, os.path.dirname(__file__))
import manifest as mf
import phonecam as pc
import phone_receiver as pr
import screenlink as sl

BASE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(BASE, "results")
JAVA = os.path.abspath(os.path.join(BASE, "..", ".android-sdk", "jdk-17.0.21.1+2", "bin", "java"))
CP = os.path.join(BASE, "android", "build", "toolclasses")
TMP = os.path.join(BASE, "android", "build", "exp_apk_frames")

# 三块“被拍的屏幕”：物理宽度 = 屏幕图宽度方向上的毫米数
DEVICES = [
    ("6.7\" 旗舰机 2400×1080", 2400, 1080, 154.7),
    ("6.5\" 千元机 1600×720", 1600, 720, 144.5),
    ("6.1\" 小屏 1080×2400（竖屏）", 1080, 2400, 68.6),
]


def java_encode(name, path, W, H, cell, outdir):
    os.makedirs(outdir, exist_ok=True)
    r = subprocess.run([JAVA, "-cp", CP, "com.screenchip.app.EncodeTool", "encode", name, path, outdir,
                        str(W), str(H), str(cell)], capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError(r.stderr)
    n = 0
    while os.path.exists(os.path.join(outdir, f"frame_{n}.pgm")):
        n += 1
    return n


def main():
    t0 = time.time()
    data = open(os.path.join(OUT, "fig_pixels.png"), "rb").read()
    fpath = os.path.join(OUT, "fig_pixels.png")
    res = {"photo": [], "e2e": [], "devices": []}

    for label, W, H, SW in DEVICES:
        res["devices"].append(dict(label=label, W=W, H=H, screen_w_mm=SW))
        for cell in (4, 6, 8, 12):
            try:
                g = sl.geom(W, H, cell)
            except ValueError as e:                        # 格子太大，这块屏放不下网格
                res["photo"].append(dict(device=label, W=W, H=H, cell=cell, ok=False, note=str(e)))
                print(label, "cell", cell, "放不下网格", flush=True)
                continue
            d = os.path.join(TMP, f"{W}x{H}c{cell}")
            try:
                n = java_encode("fig_pixels.png", fpath, W, H, cell, d)
            except RuntimeError as e:                      # 格子太大 -> 16 帧装不下 35 KB 的文件
                res["photo"].append(dict(device=label, W=W, H=H, cell=cell, k_data=g["k_data"], n_frames=0,
                                         ok=False, note="容量不足：16 帧最多 %d 字节" % (16 * g["k_data"])))
                print(label, "cell", cell, "容量不足", 16 * g["k_data"], flush=True)
                continue
            frame0 = cv2.imread(os.path.join(d, "frame_0.pgm"), cv2.IMREAD_GRAYSCALE)
            coded0 = open(os.path.join(d, "coded_0.bin"), "rb").read()
            gt = sl.frame_bits(coded0, 0, n, g).reshape(g["rows"], g["cols"])
            nvalid = sl.HDR_BITS + len(coded0) * 8                 # 只比帧头+载荷，填充位两端随机源不同
            for dist in (150, 200, 250):
                ph = pc.capture(frame0, dist=dist, screen_w_mm=SW, roll=0.8, pitch=0.4)
                rec = dict(device=label, W=W, H=H, cell=cell, dist=dist, cols=g["cols"], rows=g["rows"],
                           k_data=g["k_data"], n_frames=n)
                if ph is None:
                    rec.update(ok=False, ser=1.0, note="出画（手机没拍全）")
                    res["photo"].append(rec)
                    print(rec, flush=True)
                    continue
                data_dec, info = pr.decode_any(ph)
                rec["ok"] = bool(info.get("ok", False))
                rec["blind_cols"] = info.get("cols")
                rec["blind_rows"] = info.get("rows")
                if info.get("cols") is not None and info.get("rows") == g["rows"]:
                    q, _ = sl.sample_grid(sl.warp_box(ph, __import__("camcodec").find_screen_quad(ph)), info["cols"], info["rows"])
                    rec["ser"] = float((q.ravel()[:nvalid] != gt.ravel()[:nvalid]).mean())
                else:
                    rec["ser"] = 1.0 if data_dec is None else None
                res["photo"].append(rec)
                print(f"{label} cell={cell} dist={dist} ok={rec['ok']} SER={rec['ser']*100 if rec['ser'] is not None else -1:.3f}% cols={rec.get('blind_cols')}", flush=True)

    # ---- 端到端：挑一个真实可用的配置把整个文件传完 ----
    for label, W, H, SW, cell, dist, outname in [
            ("6.7\" 旗舰机 2400×1080", 2400, 1080, 154.7, 8, 200, "apk_photo_2400x1080_c8_200mm.jpg"),
            ("6.7\" 旗舰机 2400×1080", 2400, 1080, 154.7, 6, 200, None)]:
        d = os.path.join(TMP, f"{W}x{H}c{cell}")
        n = java_encode("fig_pixels.png", fpath, W, H, cell, d)
        frames_coded = {}
        t1 = time.time()
        for i in range(n):
            fr = cv2.imread(os.path.join(d, f"frame_{i}.pgm"), cv2.IMREAD_GRAYSCALE)
            ph = pc.capture(fr, dist=dist, screen_w_mm=SW, roll=0.8, pitch=0.4)
            if i == 0 and outname:
                cv2.imwrite(os.path.join(OUT, outname), ph, [cv2.IMWRITE_JPEG_QUALITY, 90])
                cv2.imwrite(os.path.join(OUT, "apk_frame_2400x1080_c8.png"), fr)
            got, info = pr.decode_any(ph)
            if got is not None and info.get("idx") is not None:
                frames_coded[info["idx"]] = got
        blob = mf.decode_frames(frames_coded, nsym=32, k=223)
        man = mf.unpack(blob)
        rec = dict(device=label, cell=cell, dist=dist, n_frames=n, decoded=sorted(frames_coded),
                   ok=bool(man and man["sha_ok"]), secs=round(time.time() - t1, 2))
        res["e2e"].append(rec)
        print("E2E", rec, flush=True)

    # ---- 单帧照片 + 命令行接收端（模拟用户“拍一张照 -> 跑 phone_receiver.py”） ----
    sp = os.path.join(OUT, "storage.json")
    d = os.path.join(TMP, "single_2400x1080c8")
    n = java_encode("storage.json", sp, 2400, 1080, 8, d)
    fr = cv2.imread(os.path.join(d, "frame_0.pgm"), cv2.IMREAD_GRAYSCALE)
    ph = pc.capture(fr, dist=200, screen_w_mm=154.7, roll=0.8, pitch=0.4)
    jpg = os.path.join(OUT, "apk_photo_1frame_2400x1080_c8.jpg")
    cv2.imwrite(jpg, ph, [cv2.IMWRITE_JPEG_QUALITY, 90])
    outdir = os.path.join(BASE, "recovered")
    r = subprocess.run([sys.executable, os.path.join(BASE, "src", "phone_receiver.py"), jpg, "-o", outdir],
                       capture_output=True, text=True)
    ok = r.returncode == 0 and open(os.path.join(outdir, "storage.json"), "rb").read() == open(sp, "rb").read()
    print("CLI single-photo:", r.stdout.strip().replace("\n", " | "), "->", ok)
    res["single_photo"] = dict(n_frames=n, ok=bool(ok), stdout=r.stdout.strip().splitlines())

    res["elapsed_s"] = round(time.time() - t0, 1)
    with open(os.path.join(OUT, "apk.json"), "w") as f:
        json.dump(res, f, ensure_ascii=False, indent=1)
    print("saved results/apk.json", res["elapsed_s"], "s")


if __name__ == "__main__":
    main()