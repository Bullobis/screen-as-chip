"""screen.py — 把虚拟 X 屏幕当成一块真实的显示面板来驱动。

Xvfb 提供帧缓冲，ImageMagick `display -window root` 把位图写进根窗口
（真的经过 X server 合成，不是内存里自己画图），`import -window root`
再把合成后的帧缓冲截回来。所以下面所有 BER 都是在"真过了一遍显示服务"之后测的。
"""
import os
import subprocess
import time
import atexit
import numpy as np
from PIL import Image

DISPLAY = ":77"   # 专用虚拟屏，绝不动 :99（那是用户真实桌面）
_W = {}
_SIZE = {}


def ensure(w, h, depth=24, display=DISPLAY):
    """保证 X 屏幕尺寸 = 数据帧尺寸（display -window root 小图会被居中，尺寸必须一致）。"""
    if _SIZE.get(display) == (w, h):
        return
    stop(display)
    start(w, h, depth, display)


def start(w=1920, h=1080, depth=24, display=DISPLAY):
    if display in _W:
        return _W[display]
    _SIZE[display] = (w, h)
    p = subprocess.Popen(
        ["Xvfb", display, "-screen", "0", f"{w}x{h}x{depth}", "-nolisten", "tcp"],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    _W[display] = p
    atexit.register(stop, display)
    time.sleep(1.8)
    chk = subprocess.run(["xdpyinfo", "-display", display], capture_output=True)
    if chk.returncode != 0:
        raise RuntimeError(f"Xvfb {display} 没起来，拒绝继续（防止误写用户真实桌面）")
    return p


def stop(display=DISPLAY):
    p = _W.pop(display, None)
    if p and p.poll() is None:
        p.terminate()
        try:
            p.wait(timeout=3)
        except Exception:
            p.kill()


def _env(display=DISPLAY):
    return dict(os.environ, DISPLAY=display)


def put(arr, display=DISPLAY, path="/tmp/_scr_frame.png", settle=0.42):
    """把 (H,W) 或 (H,W,3) uint8 图写满整个屏幕。返回进程句柄，需在截屏后再 kill。"""
    Image.fromarray(arr).save(path)
    p = subprocess.Popen(
        ["display", "-window", "root", path], env=_env(display),
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    time.sleep(settle)
    return p


def capture(display=DISPLAY, path="/tmp/_scr_cap.png"):
    """截取根窗口 —— 得到的是 X server 合成后的真实帧缓冲。"""
    subprocess.run(["import", "-window", "root", path], check=True, env=_env(display),
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return np.asarray(Image.open(path).convert("RGB" if False else "L"))


def capture_rgb(display=DISPLAY, path="/tmp/_scr_cap.png"):
    subprocess.run(["import", "-window", "root", path], check=True, env=_env(display),
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return np.asarray(Image.open(path).convert("RGB"))


def show_capture(arr, display=DISPLAY, path="/tmp/_scr_frame.png", settle=0.42, rgb=False):
    """上屏 -> 截屏 -> 关窗口，返回截到的帧。"""
    p = put(arr, display=display, path=path, settle=settle)
    try:
        return capture_rgb(display=display) if rgb else capture(display=display)
    finally:
        p.terminate()
        try:
            p.wait(timeout=2)
        except Exception:
            p.kill()
        time.sleep(0.08)