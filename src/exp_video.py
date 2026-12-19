"""exp_video.py — 实验六：合成一段“手机录像”，再用 phone_receiver 从视频里解出文件。

模拟：1080p30 手机录像，屏幕在 50cm 外占画面 ~86% 宽，离焦 0.64 视频像素，噪声+JPEG/H.264。
每个屏幕帧停留 0.4 s（12 个视频帧），录像 4.8 s。接收端：逐帧读 -> 找到 4 个屏幕帧 -> RS 纠错 -> 还原文件。
"""
import json
import os
import sys
import time
import numpy as np
import cv2

sys.path.insert(0, os.path.dirname(__file__))
import camcodec as cc
import manifest as mf
import phonecam as pc
import phone_receiver as pr

BASE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(BASE, "results")
REC = os.path.join(BASE, "recovered")
os.makedirs(REC, exist_ok=True)


def main():
    png_path = os.path.join(OUT, "fig_pixels.png")
    data = open(png_path, "rb").read()
    payload = mf.pack("fig_pixels.png", data)
    frames, meta = mf.encode_frames(payload, cell=4, bpp=1, nsym=32, k=223)
    print(f"文件 {len(data)} 字节, 清单 {len(payload)} 字节, {len(frames)} 个屏幕帧")

    fps = 30
    hold = round(0.4 * fps)
    vw, vh = 1920, 1080
    f_px = 3026.0 * vw / 4032.0
    vpath = os.path.join(OUT, "phone_recording.mp4")
    vw_obj = cv2.VideoWriter(vpath, cv2.VideoWriter_fourcc(*"mp4v"), fps, (vw, vh))
    t0 = time.time()
    for fi, coded in enumerate(frames):
        img = cc.build_frame(coded, fi, len(frames), cell=4, bpp=1)
        # 手机视频：轻微手持抖动（每帧小偏移）——用一个固定轻微 roll/pitch
        photo = pc.capture(img, dist=500, roll=1.5, pitch=1.0, blur=0.64, noise=2.2,
                           jpeg=88, out_w=vw, out_h=vh, f_px=f_px)
        assert photo is not None
        for _ in range(hold):
            vw_obj.write(cv2.cvtColor(photo, cv2.COLOR_GRAY2BGR))
    vw_obj.release()
    print(f"写视频 {vpath} ({os.path.getsize(vpath)/1e6:.1f} MB) 用时 {time.time()-t0:.1f}s")

    # 接收端：真的从 mp4 里读
    t0 = time.time()
    got, rmeta = pr.collect(vpath, cell=4, bpp=1)
    dt = time.time() - t0
    print(f"接收端读 {rmeta['n_read']} 视频帧, 解出屏幕帧号 {sorted(got)}, 用时 {dt:.1f}s "
          f"({rmeta['n_read']/max(dt,1e-6):.0f} fps)")
    blob = mf.decode_frames(got, nsym=32, k=223)
    man = mf.unpack(blob)
    ok = bool(man and man["sha_ok"])
    print(f"还原: name={man['name'] if man else None} size={man['size'] if man else None} "
          f"sha256={'一致 ✓' if ok else '不一致 ✗'}")
    if ok:
        with open(os.path.join(REC, man["name"]), "wb") as f:
            f.write(man["data"])
        print("已写出", os.path.join(REC, man["name"]))
    eff_kbps = len(data) * 8 / (len(frames) * 0.4) / 1000
    with open(os.path.join(OUT, "video.json"), "w") as f:
        json.dump(dict(file="fig_pixels.png", size=len(data), n_frames=len(frames),
                       fps=fps, hold_s=0.4, video_sec=len(frames) * 0.4,
                       n_video_frames=rmeta["n_read"], decoded_frames=sorted(int(x) for x in got),
                       recv_seconds=dt, ok=ok, effective_kbps=eff_kbps), f, indent=2)
    print(f"有效吞吐 ≈ {eff_kbps:.1f} kbit/s（{len(data)*8/1000:.0f} kbit / {len(frames)*0.4:.1f} s）")


if __name__ == "__main__":
    main()