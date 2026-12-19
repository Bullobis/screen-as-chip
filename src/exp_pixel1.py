"""exp_pixel1.py — “把每个 LED 像素都用上”：cell=1（1 屏幕像素 = 1 bit）的容量与光学可行性。

1) 容量表：各机型屏幕 × 格边长 1/2/3/4/6/8/12 px，列出 cols×rows、每帧净荷、16 帧单文件上限。
2) 光学实测（模拟手机拍手机，2400×1080 / 154.7 mm 屏）：
   - 12MP 主摄 26mm（4032×3024, f=3026）
   - 12MP 3x 长焦（f=9078）
   - 50MP 高像素（8160×6120, f=6052）
   在多个距离下拍 Java 编码的真实帧（cell=1/2/4），记录能否解出（SHA/CRC）与逐位 SER。
3) 最优可行配置的端到端：35,317 B 文件 -> 屏幕帧 -> 模拟拍照 -> manifest 还原 -> sha256。
写 results/pixel1.json，并保存 50MP 样张与局部放大图。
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
import camcodec as cc

BASE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(BASE, "results")
JAVA = os.path.abspath(os.path.join(BASE, "..", ".android-sdk", "jdk-17.0.21.1+2", "bin", "java"))
CP = os.path.join(BASE, "android", "build", "toolclasses")
TMP = os.path.join(BASE, "android", "build", "exp_pixel1_frames")

SW = 2400, 1080, 154.7        # 被测屏幕


def java_encode(name, path, W, H, cell, outdir):
    os.makedirs(outdir, exist_ok=True)
    for f in os.listdir(outdir):
        os.remove(os.path.join(outdir, f))
    r = subprocess.run([JAVA, "-cp", CP, "com.screenchip.app.EncodeTool", "encode", name, path, outdir,
                        str(W), str(H), str(cell)], capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError(r.stderr)
    n = 0
    while os.path.exists(os.path.join(outdir, f"frame_{n}.pgm")):
        n += 1
    return n


def read_pgm(path):
    raw = np.fromfile(path, dtype=np.uint8).tobytes()
    # P5\nW H\n255\n
    hdr = b"P5"
    pos = 2
    vals = []
    while len(vals) < 3:
        while raw[pos:pos + 1].isspace():
            pos += 1
        if raw[pos:pos + 1] == b"#":
            while raw[pos:pos + 1] != b"\n":
                pos += 1
            continue
        st = pos
        while not raw[pos:pos + 1].isspace():
            pos += 1
        vals.append(int(raw[st:pos]))
    pos += 1
    w, h, _ = vals
    return np.frombuffer(raw[pos:pos + w * h], dtype=np.uint8).reshape(h, w)


def capacity_table():
    rows = []
    for label, W, H, sw in [("6.7\" 2400×1080", 2400, 1080, 154.7), ("6.5\" 1600×720", 1600, 720, 144.5),
                            ("6.1\" 1080×2400", 1080, 2400, 68.6)]:
        for cell in (1, 2, 3, 4, 6, 8, 12):
            try:
                g = sl.geom(W, H, cell)
                rows.append(dict(device=label, cell=cell, cols=g["cols"], rows=g["rows"],
                                 k_data=g["k_data"], cap_bytes=g["cap_bytes"], max16=16 * g["k_data"],
                                 px_per_bit=cell * cell))
            except Exception as e:
                rows.append(dict(device=label, cell=cell, error=str(e)))
    return rows


CAMS = [
    ("12MP 主摄 26mm", 4032, 3024, 3026.0, [118, 130, 150, 200]),
    ("12MP 3x 长焦", 4032, 3024, 9078.0, [350, 450]),
    ("50MP 高像素 26mm", 8160, 6120, 6052.0, [117, 130, 150, 200]),
]


def optical_matrix(frames_by_cell, path):
    out = []
    W, H, sw = SW
    for cam_label, ow, oh, f_px, dists in CAMS:
        for cell, (frames, meta, g, coded) in frames_by_cell.items():
            n = len(frames)
            frame = frames[0]
            cols, rows = g["cols"], g["rows"]
            exp_bits = sl.frame_bits(coded[0], 0, n, g)
            nbits = 128 + min(len(coded[0]) * 8, len(exp_bits) - 128)
            for dist in dists:
                cam_px_per_screen_px = f_px / dist * (sw / W)
                t = time.time()
                photo = pc.capture(frame, dist=dist, f_px=f_px, out_w=ow, out_h=oh,
                                   screen_w_mm=sw, blur=1.4, noise=2.5, jpeg=88)
                if photo is None:
                    out.append(dict(cam=cam_label, cell=cell, dist=dist, cam_px_per_px=round(cam_px_per_screen_px, 2),
                                    ok=False, ser=None, note="出画"))
                    print(f"{cam_label} cell={cell} d={dist} 出画")
                    continue
                data, info = pr.decode_any(photo)
                ok = data is not None and data == coded[0]
                # 已知几何下的逐位 SER（诊断用）
                ser, nw_used = None, None
                quad = cc.find_screen_quad(photo)
                if quad is not None:
                    quad = sl.refine_quad_subpix(photo, quad)      # 与正式解码同一套亚像素角点，SER 才反映真实误码
                    nw = int(round(3.0 * (cols + 20)))
                    warped = sl.warp_box(photo, quad, nw, expand=0.0)
                    q, _ = sl.sample_grid(warped, cols, rows)
                    got = q.ravel()[:nbits]
                    ser = float(np.mean(got != exp_bits[:nbits]))
                    nw_used = nw
                rec = dict(cam=cam_label, cell=cell, dist=dist, cam_px_per_px=round(cam_px_per_screen_px, 2),
                           ok=bool(ok), ser=None if ser is None else round(ser * 100, 4),
                           cols=None if not info else info.get("cols"),
                           nw=(info or {}).get("nw"), ser_nw=nw_used,
                           note="" if ok else ((info or {}).get("reason", "CRC/SER failing")))
                out.append(rec)
                print(f"{cam_label} cell={cell} d={dist} cam_px/屏px={cam_px_per_screen_px:.2f} ok={ok} "
                      f"SER={rec['ser']}% nw={rec['nw']} ({time.time()-t:.1f}s)", flush=True)
                if cam_label.startswith("50MP") and cell == 1 and dist == 130:
                    cv2.imwrite(os.path.join(OUT, "pixel1_photo50mp_130mm.jpg"), photo, [cv2.IMWRITE_JPEG_QUALITY, 85])
                    # 取屏幕数据区一角做 1:1 放大（每屏像素 ≈ 3 相机像素）
                    h_, w_ = photo.shape
                    # 找到白框左上角，裁其右下方 260×170 相机像素
                    q0 = quad.astype(int)
                    x0, y0 = int(q0[0][0]), int(q0[0][1])
                    crop = photo[max(y0 - 5, 0):y0 + 230, max(x0 - 5, 0):x0 + 350]
                    cv2.imwrite(os.path.join(OUT, "pixel1_zoom_50mp.png"), crop)
    return out


def main():
    t0 = time.time()
    res = {}
    res["capacity"] = capacity_table()
    for r in res["capacity"]:
        if "error" not in r and r["cell"] <= 2 and r["device"].startswith("6.7"):
            print(r)
    print("capacity table rows:", len(res["capacity"]))

    # 编码真实帧（Java/APK 同一份 FrameCodec）
    path = os.path.join(OUT, "fig_pixels.png")
    data = open(path, "rb").read()
    frames_by_cell = {}
    for cell in (1, 2, 4):
        od = os.path.join(TMP, f"c{cell}")
        n = java_encode("fig_pixels.png", path, SW[0], SW[1], cell, od)
        frames = [read_pgm(os.path.join(od, f"frame_{i}.pgm")) for i in range(n)]
        coded = open(os.path.join(od, "coded_0.bin"), "rb").read()
        g = sl.geom(SW[0], SW[1], cell)
        frames_by_cell[cell] = (frames, None, g, [coded])
        print(f"cell={cell}: {n} 帧, coded0={len(coded)}B, k_data={g['k_data']}")

    res["optical"] = optical_matrix(frames_by_cell, path)

    # 端到端：找可行组合
    e2e = []
    for cam_label, ow, oh, f_px, dist in [("50MP 高像素 26mm", 8160, 6120, 6052.0, 117),
                                           ("50MP 高像素 26mm", 8160, 6120, 6052.0, 150)]:
        for cell in (1, 2):
            od = os.path.join(TMP, f"c{cell}")
            n = java_encode("fig_pixels.png", path, SW[0], SW[1], cell, od)
            frames = [read_pgm(os.path.join(od, f"frame_{i}.pgm")) for i in range(n)]
            t = time.time()
            got = []
            for fi in range(n):
                photo = pc.capture(frames[fi], dist=dist, f_px=f_px, out_w=ow, out_h=oh, screen_w_mm=SW[2])
                d, info = pr.decode_any(photo)
                if d is not None:
                    got.append((fi, info, d))
            ok = len(got) == n
            rec = dict(cam=cam_label, cell=cell, dist=dist, n_frames=n, decoded=[x[0] for x in got], ok=ok,
                       secs=round(time.time() - t, 1))
            if ok:
                blob = mf.decode_frames({x[0]: x[2] for x in got})
                u = mf.unpack(blob)
                rec["file"] = u["name"] if u else None
                rec["len"] = u["got"] if u else 0
                rec["sha256_ok"] = bool(u and u["sha_ok"] and u["data"] == data)
            e2e.append(rec)
            print("E2E", rec, flush=True)
    res["e2e"] = e2e
    res["elapsed_s"] = round(time.time() - t0, 1)
    json.dump(res, open(os.path.join(OUT, "pixel1.json"), "w"), ensure_ascii=False, indent=1)
    print("saved results/pixel1.json", res["elapsed_s"], "s")


if __name__ == "__main__":
    main()