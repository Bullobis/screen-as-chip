"""exp_phone.py — 实验四：用“便宜手机”的物理参数拍屏幕，看还能读回多少。

12MP 4:3 (4032×3024)、26mm 等效、离焦 sigma 1.4 相机像素、暗角 22%、亮度梯度 ±7%、
读出+散粒噪声、JPEG 88。接收端：找白框四角 -> 透视拉正 -> 逐格采样 -> 局部归一化 -> 量化。
同时测 Reed-Solomon 纠错前后。
"""
import json
import os
import sys
import time
import numpy as np

sys.path.insert(0, os.path.dirname(__file__))
import camcodec as cc
import phonecam as pc

OUT = os.path.join(os.path.dirname(__file__), "..", "results")
os.makedirs(OUT, exist_ok=True)


def ideal_grid(img, cell, bpp):
    rows, cols = cc.grid_shape(cell)
    cores = img[cc.INNER:cc.INNER + rows * cell, cc.INNER:cc.INNER + cols * cell]
    c = cell // 2
    g = cores[c::cell, c::cell].astype(np.float32)
    step = 255 // ((1 << bpp) - 1)
    return np.clip(np.rint(g / step), 0, (1 << bpp) - 1).astype(np.uint8)


def ser_of(q, q_ideal):
    return float(np.count_nonzero(q != q_ideal)) / q_ideal.size


def run_sweep():
    rng = np.random.default_rng(2026)
    rows = []
    for dist in [450, 500, 600, 800, 1100]:
        for cell in [3, 4, 6, 8, 12]:
            for bpp in [1, 2]:
                nb = min(4000, cc.frame_capacity(cell, bpp))
                data = rng.integers(0, 256, nb, dtype=np.uint8).tobytes()
                img = cc.build_frame(data, 0, 1, cell=cell, bpp=bpp)
                photo = pc.capture(img, dist=dist)
                if photo is None:
                    continue
                quad = cc.find_screen_quad(photo)
                if quad is None:
                    rows.append(dict(dist=dist, cell=cell, bpp=bpp, ser=1.0, ok=False))
                    continue
                warped = cc.warp_to_screen(photo, quad)
                q, _, _ = cc.sample_grid(warped, cell, bpp)
                q_ideal = ideal_grid(img, cell, bpp)
                ser = ser_of(q, q_ideal)
                out, info = cc.decode_warped(warped, cell, bpp)
                ok = bool(info.get("ok")) and out == data
                cap = cc.frame_capacity(cell, bpp)
                rows.append(dict(dist=dist, cell=cell, bpp=bpp, ser=ser, ok=ok,
                                 capacity_bytes=cap))
                print(f"dist={dist:4d}mm cell={cell:2d}px bpp={bpp}  SER={ser*100:7.3f}%  "
                      f"帧={cap/1024:6.2f}KiB  解码={'✓' if ok else '✗'}")
        print()
    return rows


def run_rs():
    """带 RS 的整帧传输：payload 放进 4px 格、1 bit/格的一帧。"""
    import camcodec as cc
    rng = np.random.default_rng(7)
    cap = cc.frame_capacity(4, 1)          # 13,304 B
    nblocks = cap // 255
    k_data = nblocks * 223                 # 46*223 = 10,258 B
    payload = rng.integers(0, 256, k_data, dtype=np.uint8).tobytes()
    coded = cc.rs_encode(payload, nsym=32, k=223)
    assert len(coded) <= cap
    img = cc.build_frame(coded, 0, 1, cell=4, bpp=1)
    res = []
    for dist in [450, 500, 600, 800]:
        photo = pc.capture(img, dist=dist)
        quad = cc.find_screen_quad(photo)
        warped = cc.warp_to_screen(photo, quad)
        raw, info = cc.decode_warped(warped, 4, 1)
        raw_ok = bool(info.get("ok")) and raw == coded
        q, _, _ = cc.sample_grid(warped, 4, 1)
        q_ideal = ideal_grid(img, 4, 1)
        ser = ser_of(q, q_ideal)
        # RS 解码（用被噪声/误差污染后的码字；跳过 96 位帧头）
        coded_noisy = cc.bits_to_bytes(cc.payload_bits(q)[: len(coded) * 8])
        dec, st = cc.rs_decode(coded_noisy, nsym=32, k=223)
        dec_ok = dec[: len(payload)] == payload
        res.append(dict(dist=dist, ser=ser, raw_crc_ok=raw_ok,
                        rs_blocks=st["blocks"], rs_corrected_bytes=st["corrected_bytes"],
                        rs_ok=dec_ok))
        print(f"[RS] dist={dist}mm SER={ser*100:6.3f}% 无RS整帧={'✓' if raw_ok else '✗'} "
              f"RS纠正字节={st['corrected_bytes']:4d}  RS后={'✓' if dec_ok else '✗'}")
    return res


def run_tilt():
    """倾斜拍摄：yaw / roll 不同角度下还能不能读回来（4px 格 1bit/格，500mm）。"""
    rng = np.random.default_rng(31)
    data = rng.integers(0, 256, 3000, dtype=np.uint8).tobytes()
    img = cc.build_frame(data, 0, 1, cell=4, bpp=1)
    out = []
    for yaw, roll, pitch in [(0, 0, 0), (8, 0, 0), (15, 0, 0), (22, 0, 0),
                             (0, 8, 0), (0, 16, 0), (10, 8, 0), (12, 8, 4)]:
        photo = pc.capture(img, dist=650, yaw=yaw, roll=roll, pitch=pitch)
        if photo is None:
            out.append(dict(yaw=yaw, roll=roll, pitch=pitch, ok=False, ser=1.0, note="out of frame"))
            print(f"[倾斜] yaw={yaw:2d} roll={roll:2d} pitch={pitch:2d}  出画")
            continue
        quad = cc.find_screen_quad(photo)
        warped = cc.warp_to_screen(photo, quad) if quad is not None else None
        if warped is None:
            out.append(dict(yaw=yaw, roll=roll, pitch=pitch, ok=False, ser=1.0, note="no quad"))
            continue
        q, _, _ = cc.sample_grid(warped, 4, 1)
        ser = ser_of(q, ideal_grid(img, 4, 1))
        dec, info = cc.decode_warped(warped, 4, 1)
        ok = bool(info.get("ok")) and dec == data
        out.append(dict(yaw=yaw, roll=roll, pitch=pitch, ok=ok, ser=ser))
        print(f"[倾斜] yaw={yaw:2d} roll={roll:2d} pitch={pitch:2d}  SER={ser*100:6.3f}%  解码={'✓' if ok else '✗'}")
    return out


def run_e2e_file():
    """把真实文件（README.md + 一张 131KB 的 PNG）分帧过手机相机，RS 纠错后逐字节还原。"""
    import pathlib
    base = pathlib.Path(__file__).resolve().parent.parent
    files = [base / "README.md", base / "results" / "fig_channel.png"]
    payload = b"".join(f.read_bytes() for f in files)
    cell, bpp, nsym, k = 4, 1, 32, 223
    cap = cc.frame_capacity(cell, bpp)
    nblocks = cap // 255
    k_data = nblocks * 223
    frames = []
    for i in range(0, len(payload), k_data):
        chunk = payload[i:i + k_data]
        frames.append(cc.rs_encode(chunk, nsym=nsym, k=k))
    print(f"\n{ [f.name for f in files] } 共 {len(payload)} 字节 -> {len(frames)} 帧（每帧有效 {k_data} 字节）")
    recv = {}
    for fi, coded in enumerate(frames):
        img = cc.build_frame(coded, fi, len(frames), cell=cell, bpp=bpp)
        photo = pc.capture(img, dist=500)
        quad = cc.find_screen_quad(photo)
        warped = cc.warp_to_screen(photo, quad)
        q, _, _ = cc.sample_grid(warped, cell, bpp)
        q_ideal = ideal_grid(img, cell, bpp)
        ser = ser_of(q, q_ideal)
        noisy = cc.bits_to_bytes(cc.payload_bits(q)[: len(coded) * 8])
        dec, st = cc.rs_decode(noisy, nsym=nsym, k=k)
        recv[fi] = dec
        print(f" 帧{fi}: SER={ser*100:.3f}% 纠正={st['corrected_bytes']} 字节")
    out = b"".join(recv[i] for i in range(len(frames)))[: len(payload)]
    ok = out == payload
    print(f"端到端还原：{len(out)} 字节  sha256 {'一致 ✓' if ok else '不一致 ✗'} ({cc.sha16(out)} vs {cc.sha16(payload)})")
    return dict(bytes=len(payload), frames=len(frames), k_data_per_frame=k_data, ok=ok,
                sha=cc.sha16(payload))


def save_sample():
    """存一张真实参数下的手机照片 + 拉正后的图，给报告/图表用。"""
    import cv2
    readme = pathlib.Path(__file__).resolve().parent.parent / "README.md" if False else None
    import pathlib as _pl
    readme = _pl.Path(__file__).resolve().parent.parent / "README.md"
    chunk = readme.read_bytes()[:10400]
    coded = cc.rs_encode(chunk, 32, 223)[: cc.frame_capacity(4, 1)]
    img = cc.build_frame(coded, 0, 1, cell=4, bpp=1)
    photo = pc.capture(img, dist=500, yaw=0, roll=0, pitch=0)
    cv2.imwrite(f"{OUT}/phone_photo.jpg", photo, [cv2.IMWRITE_JPEG_QUALITY, 88])
    quad = cc.find_screen_quad(photo)
    warped = cc.warp_to_screen(photo, quad)
    cv2.imwrite(f"{OUT}/phone_warped.png", warped)
    dec, info = cc.decode_warped(warped, 4, 1)
    print("sample saved, decode ok:", bool(info.get("ok")) and dec == coded)


def main():
    res = {}
    res["sweep"] = run_sweep()
    res["tilt"] = run_tilt()
    res["rs"] = run_rs()
    res["e2e"] = run_e2e_file()
    save_sample()
    with open(f"{OUT}/phone.json", "w") as f:
        json.dump(res, f, indent=2)


if __name__ == "__main__":
    main()