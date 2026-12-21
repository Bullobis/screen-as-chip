package com.screenchip.app;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Rect;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Vibrator;
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 相机解码页：打开后置摄像头，实时抓 YUV 帧的 Y 平面交给 CamDecoder，
 * 逐帧盲同步 + 采样 + RS 纠错，收齐 n 帧后用 FrameCodec.assemble 还原文件，
 * 同时发布到相册/下载（VideoIo.publishFile）并在应用外部目录留一份副本。
 * v1.7：变焦 1×/2×/3×、锁定曝光/对焦、新帧震动反馈、未识别原因提示。不需要网络。
 */
public class CamActivity extends Activity {
    private SurfaceView preview;
    private TextView status;
    private Button againBtn, shareBtn, zoomBtn, lockBtn;
    private static final float[] ZOOMS = {1f, 2f, 3f};
    private int zoomStep = 0;
    private boolean locked = false;
    private CaptureRequest.Builder reqBuilder;
    private Surface previewSurface;
    private Vibrator vib;
    private long lastDiagMs = 0;
    private android.net.Uri shareUri;
    private String shareMime;

    private HandlerThread camThread, decThread;
    private Handler camHandler, decHandler;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private String camId;
    private CameraCharacteristics chars;
    private int rw, rh;

    private final CamDecoder decoder = new CamDecoder();
    private byte[] ybuf;
    private volatile boolean busy = false;
    private volatile boolean done = false;
    private final Map<Integer, byte[]> frames = new TreeMap<>();
    private int nFrames = -1;
    private int decW, decH;
    private boolean started = false;
    private boolean requested = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        preview = new SurfaceView(this);
        root.addView(preview, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        status = new TextView(this);
        status.setText("正在申请相机权限…");
        status.setTextSize(14);
        status.setTextColor(0xFFE8E8EE);
        status.setBackgroundColor(0xB0000000);
        status.setPadding(dp(14), dp(10), dp(14), dp(10));
        status.setLineSpacing(dp(3), 1f);
        root.addView(status, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(dp(10), dp(8), dp(10), dp(14));
        Button back = mkBtn("← 返回");
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                finish();
            }
        });
        againBtn = mkBtn("继续扫下一份");
        againBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                frames.clear();
                nFrames = -1;
                done = false;
                againBtn.setVisibility(View.GONE);
                shareBtn.setVisibility(View.GONE);
                shareUri = null;
                status.setText("已清空，继续对着屏幕保持稳定…");
            }
        });
        againBtn.setVisibility(View.GONE);
        shareBtn = mkBtn("分享 / 发送文件");
        shareBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!VideoIo.share(CamActivity.this, shareUri, shareMime)) {
                    status.setText(status.getText() + "\n（当前系统上请到相册 / 文件管理里查看该文件）");
                }
            }
        });
        shareBtn.setVisibility(View.GONE);
        bar.addView(back);
        bar.addView(againBtn);
        bar.addView(shareBtn);

        // v1.7：相机工具条（变焦 / 锁定曝光对焦）——拍照读屏更稳
        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setPadding(dp(10), dp(2), dp(10), 0);
        zoomBtn = mkBtn("变焦 1×");
        zoomBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                zoomStep = (zoomStep + 1) % ZOOMS.length;
                zoomBtn.setText("变焦 " + (int) ZOOMS[zoomStep] + "×");
                applyCaptureSettings();
            }
        });
        lockBtn = mkBtn("锁定曝光/对焦");
        lockBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                locked = !locked;
                lockBtn.setText(locked ? "已锁定（点此解锁）" : "锁定曝光/对焦");
                lockBtn.setBackgroundColor(locked ? 0xFF39D98A : 0xFF5B9DFF);
                applyCaptureSettings();
                if (locked) setStatus("已锁定曝光/对焦：画面亮度与清晰度不再自动变化（适合固定距离拍另一台手机）。\n" + "变焦 " + (int) ZOOMS[zoomStep] + "× · 再点一次“已锁定”解锁。");
            }
        });
        tools.addView(zoomBtn);
        tools.addView(lockBtn);

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.addView(tools);
        bottom.addView(bar);
        root.addView(bottom, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        vib = (Vibrator) getSystemService(VIBRATOR_SERVICE);

        setContentView(root);

        preview.getHolder().addCallback(new SurfaceHolder.Callback() {
            public void surfaceCreated(SurfaceHolder h) {
                if (started) createSession();
            }

            public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {
            }

            public void surfaceDestroyed(SurfaceHolder h) {
            }
        });

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requested = true;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 9);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (camera == null && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera();
        }
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private Button mkBtn(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(0xFF0F1116);
        b.setBackgroundColor(0xFF5B9DFF);
        b.setStateListAnimator(null);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(4), 0, dp(4), 0);
        b.setLayoutParams(lp);
        return b;
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grant) {
        super.onRequestPermissionsResult(req, perms, grant);
        if (req == 9) {
            if (grant.length > 0 && grant[0] == PackageManager.PERMISSION_GRANTED) startCamera();
            else status.setText("没有相机权限，无法解码。请到系统设置里给本应用授相机权限后重试。");
        }
    }

    // ============================================================ 相机
    private void startCamera() {
        try {
            if (camThread == null) {
                camThread = new HandlerThread("cam");
                camThread.start();
                camHandler = new Handler(camThread.getLooper());
                decThread = new HandlerThread("dec");
                decThread.start();
                decHandler = new Handler(decThread.getLooper());
            }

            CameraManager cm = (CameraManager) getSystemService(CAMERA_SERVICE);
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    camId = id;
                    chars = cc;
                    break;
                }
            }
            if (camId == null) {
                status.setText("没找到后置摄像头。");
                return;
            }
            StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) {
                status.setText("相机不支持配置查询。");
                return;
            }
            Size[] ys = map.getOutputSizes(android.graphics.ImageFormat.YUV_420_888);
            if (ys == null || ys.length == 0) {
                status.setText("相机不支持 YUV 输出。");
                return;
            }
            // 取最大的 YUV 尺寸（限制在 ~13 MP 以内，防止内存/耗时爆）
            Size best = null;
            for (Size s : ys) {
                long area = (long) s.getWidth() * s.getHeight();
                if (area > 13500000L || s.getWidth() > 4200 || s.getHeight() > 4200) continue;
                if (best == null || area > (long) best.getWidth() * best.getHeight()) best = s;
            }
            if (best == null) best = ys[0];
            rw = best.getWidth();
            rh = best.getHeight();
            reader = ImageReader.newInstance(rw, rh, android.graphics.ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                public void onImageAvailable(ImageReader r) {
                    onFrame(r);
                }
            }, camHandler);

            status.setText("正在打开相机…（捕获分辨率 " + rw + "×" + rh + "）");
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
            started = true;
            cm.openCamera(camId, new CameraDevice.StateCallback() {
                public void onOpened(CameraDevice c) {
                    camera = c;
                    createSession();
                }

                public void onDisconnected(CameraDevice c) {
                    c.close();
                    camera = null;
                }

                public void onError(CameraDevice c, int err) {
                    c.close();
                    camera = null;
                    setStatus("相机出错：" + err);
                }
            }, camHandler);
        } catch (Exception e) {
            setStatus("打开相机失败：" + e);
        }
    }

    private void createSession() {
        try {
            if (camera == null || reader == null || preview == null) return;
            Surface ps = preview.getHolder().getSurface();
            if (ps == null || !ps.isValid()) return;
            if (session != null) {
                try {
                    session.close();
                } catch (Exception ignored) {
                }
                session = null;
            }
            List<Surface> surfs = new ArrayList<>();
            surfs.add(ps);
            surfs.add(reader.getSurface());
            final Surface psurf = ps;
            camera.createCaptureSession(surfs, new CameraCaptureSession.StateCallback() {
                public void onConfigured(CameraCaptureSession s) {
                    session = s;
                    try {
                        previewSurface = psurf;
                        CaptureRequest.Builder b = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                        b.addTarget(psurf);
                        b.addTarget(reader.getSurface());
                        reqBuilder = b;
                        applyCaptureSettings();
                        setStatus("相机已就绪：把另一台手机屏幕上的白框像素网格放进画面，越满、越正、越稳越好。\n捕获 " + rw + "×" + rh + " · 支持格子 1~12 px（自动识别 cols/rows）\n下方可「变焦 1×/2×/3×」放大画面、「锁定曝光/对焦」防闪烁；每收到一帧会震动一下。");
                    } catch (Exception e) {
                        setStatus("发起预览失败：" + e);
                    }
                }

                public void onConfigureFailed(CameraCaptureSession s) {
                    setStatus("相机会话配置失败。");
                }
            }, camHandler);
        } catch (Exception e) {
            setStatus("建立相机会话失败：" + e);
        }
    }

    /** 把当前变焦倍数 / 曝光对焦锁定状态应用到预览请求（v1.7）。 */
    private void applyCaptureSettings() {
        try {
            if (camera == null || session == null || reqBuilder == null) return;
            // 对焦：锁定时用 OFF（停在当前焦距附近），否则连续对焦
            try {
                int[] afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
                boolean canOff = false, canCont = false;
                if (afModes != null) {
                    for (int m : afModes) {
                        if (m == CaptureRequest.CONTROL_AF_MODE_OFF) canOff = true;
                        if (m == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) canCont = true;
                    }
                }
                if (locked && canOff) reqBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                else if (canCont) reqBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            } catch (Exception ignored) {
            }
            try {
                reqBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                reqBuilder.set(CaptureRequest.CONTROL_AE_LOCK, locked);
            } catch (Exception ignored) {
            }
            // 变焦：用 SCALER_CROP_REGION 裁剪传感器有效区域（API 21+ 通用；不依赖 API 30 的 CONTROL_ZOOM_RATIO）
            try {
                Rect active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                if (active != null) {
                    float z = ZOOMS[zoomStep];
                    int cw = active.width(), ch = active.height();
                    int nw = Math.max(16, (int) (cw / z)), nh = Math.max(16, (int) (ch / z));
                    int l = active.left + (cw - nw) / 2, t = active.top + (ch - nh) / 2;
                    reqBuilder.set(CaptureRequest.SCALER_CROP_REGION, new Rect(l, t, l + nw, t + nh));
                }
            } catch (Exception ignored) {
            }
            session.setRepeatingRequest(reqBuilder.build(), null, camHandler);
        } catch (Exception ignored) {
        }
    }

    // ============================================================ 帧处理
    private void onFrame(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) return;
            if (busy || done) return;
            Image.Plane p0 = img.getPlanes()[0];
            ByteBuffer buf = p0.getBuffer();
            int w = img.getWidth(), h = img.getHeight();
            int rowStride = p0.getRowStride(), pxStride = p0.getPixelStride();
            if (ybuf == null || ybuf.length < w * h) ybuf = new byte[w * h];
            if (pxStride == 1 && rowStride == w) {
                buf.position(0);
                buf.get(ybuf, 0, w * h);
            } else if (pxStride == 1) {
                for (int y = 0; y < h; y++) {
                    buf.position(y * rowStride);
                    buf.get(ybuf, y * w, w);
                }
            } else {
                for (int y = 0; y < h; y++) {
                    int base = y * rowStride;
                    for (int x = 0; x < w; x++) ybuf[y * w + x] = buf.get(base + x * pxStride);
                }
            }
            busy = true;
            decW = w;
            decH = h;
            decHandler.post(new Runnable() {
                public void run() {
                    decodeOnce();
                }
            });
        } catch (Exception ignored) {
        } finally {
            if (img != null) {
                try {
                    img.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void decodeOnce() {
        try {
            CamDecoder.Frame f = decoder.decode(ybuf, decW, decH);
            if (f != null) {
                if (!frames.containsKey(f.idx)) {
                    frames.put(f.idx, f.coded);
                    nFrames = f.n;
                    final int got = frames.size(), tot = f.n;
                    try {
                        if (vib != null) vib.vibrate(45);          // v1.7：收到新帧震动一下（进度反馈）
                    } catch (Exception ignored) {
                    }
                    setStatus("已收到第 " + (f.idx + 1) + " 帧 / 共 " + tot + " 帧（已齐 " + got + "/" + tot + "）\n保持稳定，等其余帧循环出现…");
                }
                if (nFrames > 0 && frames.size() >= nFrames) {
                    FrameCodec.Manifest m = FrameCodec.assemble(new TreeMap<>(frames));
                    if (m != null) {
                        done = true;
                        saveFile(m);
                    }
                }
            } else if (frames.isEmpty()) {
                // v1.7 诊断：还没收到任何帧时，最多每 1.5 s 把最近一次失败原因写进状态栏，方便对照调整
                long now = System.currentTimeMillis();
                if (now - lastDiagMs > 1500 && decoder.why != null && decoder.why.length() > 0) {
                    lastDiagMs = now;
                    setStatus("正在找屏幕帧…（最近一次未识别原因：" + decoder.why + "）\n提示：让白框占满画面、对焦清楚；可用下方“变焦”放大、“锁定曝光/对焦”防止亮度闪动。");
                }
            }
        } catch (Exception ignored) {
        } finally {
            busy = false;
        }
    }

    private void saveFile(FrameCodec.Manifest m) {
        // 应用私有目录留一份副本；同时发布到用户可见的公共位置（图片→相册、其余→下载）
        final File priv = VideoIo.saveManifest(this, m);
        final VideoIo.Published pub = VideoIo.publishFile(this, m.name, m.data);
        shareUri = pub != null ? pub.uri : null;
        shareMime = pub != null ? pub.mime : null;
        final boolean canShare = shareUri != null && "content".equals(shareUri.getScheme());
        String msg;
        if (pub != null && pub.ok) {
            msg = "✓ 解码完成并已还原文件：\n" + m.name + "　" + m.data.length + " 字节\nSHA-256 校验通过 ✓\n"
                    + "已保存到 " + pub.kind + "：\n" + pub.relativePath + "\n"
                    + "（应用目录副本：" + (priv != null ? priv.getAbsolutePath() : "无") + "）";
        } else {
            msg = "✓ 解码完成并已还原文件：\n" + m.name + "　" + m.data.length + " 字节\nSHA-256 校验通过 ✓\n"
                    + "⚠ 未能写入公共目录（相册/下载），只存在应用目录：\n" + (priv != null ? priv.getAbsolutePath() : "写文件失败");
        }
        setStatus(msg);
        runOnUiThread(new Runnable() {
            public void run() {
                againBtn.setVisibility(View.VISIBLE);
                shareBtn.setVisibility(canShare ? View.VISIBLE : View.GONE);
            }
        });
    }

    private void setStatus(final String s) {
        runOnUiThread(new Runnable() {
            public void run() {
                status.setText(s);
            }
        });
    }

    // ============================================================ 生命周期
    @Override
    protected void onPause() {
        super.onPause();
        closeAll();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        closeAll();
        if (camThread != null) camThread.quitSafely();
        if (decThread != null) decThread.quitSafely();
    }

    private void closeAll() {
        try {
            if (session != null) session.close();
        } catch (Exception ignored) {
        }
        session = null;
        try {
            if (camera != null) camera.close();
        } catch (Exception ignored) {
        }
        camera = null;
        try {
            if (reader != null) reader.close();
        } catch (Exception ignored) {
        }
        reader = null;
    }
}