"""phonecam.py — 用一台“便宜手机”的物理参数，把屏幕拍成照片。

物理量：默认 27" 16:9 屏幕（597.7×336.2 mm，0.311 mm/px），也可传任意屏幕图 + screen_w_mm
（如 6.7" 手机屏 2400×1080 → screen_w_mm=154.7）；12MP 4:3 传感器 4032×3024；
26mm 等效焦距（对角 FOV≈79.5°，f_px≈3026）；离焦高斯 sigma；暗角 cos^4；
屏幕亮度不均匀；传感器噪声；JPEG 压缩。
"""
import io
import numpy as np
import cv2

SCREEN_W_MM, SCREEN_H_MM = 597.7, 336.2
W, H = 1920, 1080
MM_PER_PX = SCREEN_W_MM / W


def _rot(yaw, pitch, roll):
    """yaw 绕 y（左右偏），pitch 绕 x（俯仰），roll 绕 z（旋转）。角度制。"""
    ya, pi, ro = np.radians([yaw, pitch, roll])
    Ry = np.array([[np.cos(ya), 0, np.sin(ya)], [0, 1, 0], [-np.sin(ya), 0, np.cos(ya)]])
    Rx = np.array([[1, 0, 0], [0, np.cos(pi), -np.sin(pi)], [0, np.sin(pi), np.cos(pi)]])
    Rz = np.array([[np.cos(ro), -np.sin(ro), 0], [np.sin(ro), np.cos(ro), 0], [0, 0, 1]])
    return Rz @ Rx @ Ry


def project(cam_pts_mm, cam):
    """屏幕平面上的物理点(mm) -> 相机像素坐标。cam 里带 W_s/H_s/mm（屏幕图像素尺寸与每像素毫米数）。"""
    f = cam.get("f_px", 3026.0)
    cx, cy = cam.get("out_w", 4032) / 2, cam.get("out_h", 3024) / 2
    W_s, H_s, mm = cam.get("W_s", W), cam.get("H_s", H), cam.get("mm", MM_PER_PX)
    R = _rot(cam.get("yaw", 0), cam.get("pitch", 0), cam.get("roll", 0))
    # 相机绕着屏幕中心转（等效于把镜头对准屏幕中心）：Xc(屏幕中心) = (tx, ty, dist)
    Pc = np.array([W_s * mm / 2, H_s * mm / 2, 0.0])
    C = Pc - R.T @ np.array([cam.get("tx", 0), cam.get("ty", 0), cam.get("dist", 500.0)])
    P = np.asarray(cam_pts_mm, dtype=np.float64)
    Xc = (R @ (P - C).T).T
    u = f * Xc[:, 0] / Xc[:, 2] + cx
    v = f * Xc[:, 1] / Xc[:, 2] + cy
    return np.stack([u, v], axis=1).astype(np.float32)


def capture(screen_img, dist=500.0, yaw=0.0, pitch=0.0, roll=0.0, tx=0.0, ty=0.0,
            blur=1.4, noise=2.5, jpeg=88, vignette=0.22, gradient=0.07,
            out_w=4032, out_h=3024, f_px=3026.0, bg=18, return_photo=False,
            screen_w_mm=SCREEN_W_MM):
    """模拟手机拍一张屏幕照片，返回 photo_gray；失败(画面出框)返回 None。

    screen_img 可以是任意像素尺寸的屏幕图（例如手机自己的 2400×1080）；
    用 screen_w_mm 给出该屏幕的物理宽度（mm），高度按图像宽高比推出。
    """
    H_s, W_s = screen_img.shape[:2]
    mm = screen_w_mm / float(W_s)
    cam = dict(dist=dist, yaw=yaw, pitch=pitch, roll=roll, tx=tx, ty=ty,
               out_w=out_w, out_h=out_h, f_px=f_px, W_s=W_s, H_s=H_s, mm=mm)
    corners_px = np.array([[0, 0], [W_s, 0], [W_s, H_s], [0, H_s]], dtype=np.float32)
    corners_mm = np.c_[corners_px * mm, np.zeros((4,), dtype=np.float32)]
    dst = project(corners_mm, cam)
    # 屏幕四角必须都落在照片内（否则手机没拍全）
    if not ((dst[:, 0] > 0) & (dst[:, 0] < out_w) & (dst[:, 1] > 0) & (dst[:, 1] < out_h)).all():
        return None
    M = cv2.getPerspectiveTransform(corners_px, dst)
    photo = cv2.warpPerspective(screen_img, M, (out_w, out_h), flags=cv2.INTER_LINEAR,
                                borderValue=bg).astype(np.float32)

    # 离焦
    if blur > 0:
        photo = cv2.GaussianBlur(photo, (0, 0), blur)
    # 暗角 + 亮度梯度 + 曝光
    yy, xx = np.mgrid[0:out_h, 0:out_w].astype(np.float32)
    r = np.sqrt(((xx - out_w / 2) / (out_w / 2)) ** 2 + ((yy - out_h / 2) / (out_h / 2)) ** 2)
    photo *= (1.0 - vignette * np.clip(r, 0, 1.5) ** 2)
    photo *= (1.0 + gradient * (xx / out_w - 0.5) * 2)
    # 传感器噪声（读出噪声 + 散粒噪声）
    rng = np.random.default_rng(11)
    photo += rng.normal(0, noise, photo.shape).astype(np.float32)
    photo += rng.normal(0, 1.0, photo.shape).astype(np.float32) * np.sqrt(np.maximum(photo, 0)) * 0.25
    photo = np.clip(photo, 0, 255).astype(np.uint8)
    # JPEG
    if jpeg:
        ok, enc = cv2.imencode(".jpg", photo, [cv2.IMWRITE_JPEG_QUALITY, int(jpeg)])
        photo = cv2.imdecode(enc, cv2.IMREAD_GRAYSCALE)
    return photo